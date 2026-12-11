package recovery

import (
	"fmt"
	"regexp"
	"strconv"
	"strings"
	"time"
)

type change struct {
	action, schema, table string
	before, after         map[int]string
}
type transaction struct {
	start, end int
	at         time.Time
	changes    []change
	evidence   string
}

var txPattern = regexp.MustCompile(`(?m)^# at (\d+)\n[^\n]*\b(?:Anonymous_GTID|GTID)\b[^\n]*transaction_length=(\d+)`)
var timestampPattern = regexp.MustCompile(`original_commit_timestamp=(\d+)`)
var rowPattern = regexp.MustCompile("(?m)^### (INSERT INTO|UPDATE|DELETE FROM) `([^`]+)`\\.`([^`]+)`\\n")
var valuePattern = regexp.MustCompile(`(?m)^###   @(\d+)=(.*?) /\*`)

func transactions(decoded string) []transaction {
	starts := txPattern.FindAllStringSubmatchIndex(decoded, -1)
	out := []transaction{}
	for i, m := range starts {
		end := len(decoded)
		if i+1 < len(starts) {
			end = starts[i+1][0]
		}
		block := decoded[m[0]:end]
		start, _ := strconv.Atoi(decoded[m[2]:m[3]])
		length, _ := strconv.Atoi(decoded[m[4]:m[5]])
		tx := transaction{start: start, end: start + length, evidence: block}
		if ts := timestampPattern.FindStringSubmatch(block); ts != nil {
			micros, _ := strconv.ParseInt(ts[1], 10, 64)
			tx.at = time.UnixMicro(micros).UTC()
		}
		events := rowPattern.FindAllStringSubmatchIndex(block, -1)
		for j, e := range events {
			limit := len(block)
			if j+1 < len(events) {
				limit = events[j+1][0]
			}
			body := block[e[1]:limit]
			if at := strings.Index(body, "\n# at "); at >= 0 {
				body = body[:at]
			}
			c := change{action: block[e[2]:e[3]], schema: block[e[4]:e[5]], table: block[e[6]:e[7]], before: map[int]string{}, after: map[int]string{}}
			pieces := strings.SplitN(body, "### SET\n", 2)
			read := func(body string, m map[int]string) {
				for _, v := range valuePattern.FindAllStringSubmatch(body, -1) {
					n, _ := strconv.Atoi(v[1])
					m[n] = v[2]
				}
			}
			if len(pieces) == 2 {
				read(pieces[0], c.before)
				read(pieces[1], c.after)
			} else {
				read(body, c.before)
			}
			tx.changes = append(tx.changes, c)
		}
		out = append(out, tx)
	}
	return out
}

// LogRange는 Start부터 End 직전까지의 바이너리 로그 바이트 범위를 지정합니다.
type LogRange struct {
	File  string `json:"file"`
	Start int    `json:"start"`
	End   int    `json:"end"`
}

// PlanInput은 해석된 근거, 기준 행 수, 요청한 복구 기준 시각과 제외 대상을 제공합니다.
type PlanInput struct {
	Schema, Purpose, At string
	Excluded            []string
	Tables              map[string]int64
	Logs                []DecodedLog
}

// DecodedLog는 mysqlbinlog 해석 결과와 복구에 사용할 수 있는 검증된 바이트 범위를 연결합니다.
type DecodedLog struct {
	Name, Text string
	Start, End int
}

// Plan은 검증된 백업과 완결된 ROW 트랜잭션을 바탕으로 기대값을 계산합니다.
// 정책에 특정 테이블 이름이나 업무 식별자를 내장하지 않습니다.
func Plan(input PlanInput) (map[string]any, error) {
	at, err := time.Parse(time.RFC3339Nano, input.At)
	if err != nil {
		return nil, fmt.Errorf("복구 시각 형식 오류")
	}
	if input.Purpose != "INSPECT" && input.Purpose != "RESUME_SERVICE" {
		return nil, fmt.Errorf("운영 DB 보정은 업무별 수정 계획 필요")
	}
	counts := map[string]int64{}
	for k, v := range input.Tables {
		counts[k] = v
	}
	excluded := map[string]bool{}
	for _, id := range input.Excluded {
		excluded[id] = true
	}
	found := map[string]bool{}
	ranges := []LogRange{}
	timeline := []map[string]any{}
	blockers := []string{}
	add := func(s string) {
		for _, v := range blockers {
			if v == s {
				return
			}
		}
		blockers = append(blockers, s)
	}
	// 업무 의존성은 여러 테이블에 걸칠 수 있으므로 이후 변경에는 명시적인 검토가 필요합니다.
	skippedAny := false
	currentSchema := ""
	usePattern := regexp.MustCompile("(?im)^use (?:`([^`]+)`|([a-zA-Z0-9_$]+))")
	qualifiedSource := regexp.MustCompile("(?i)(?:`" + regexp.QuoteMeta(input.Schema) + "`|\\b" + regexp.QuoteMeta(input.Schema) + ")\\s*\\.")
	for _, log := range input.Logs {
		for _, tx := range transactions(log.Text) {
			uses := usePattern.FindAllStringSubmatch(tx.evidence, -1)
			if len(uses) > 0 {
				u := uses[len(uses)-1]
				currentSchema = u[1]
				if currentSchema == "" {
					currentSchema = u[2]
				}
			}
			if tx.start < log.Start || tx.end > log.End {
				continue
			}
			if tx.at.IsZero() {
				return nil, fmt.Errorf("트랜잭션 COMMIT 시각 미확인")
			}
			source := []change{}
			for _, c := range tx.changes {
				if c.schema == input.Schema {
					source = append(source, c)
				}
			}
			if len(source) == 0 {
				if !tx.at.After(at) && len(tx.changes) == 0 && (currentSchema == "" || currentSchema == input.Schema || qualifiedSource.MatchString(tx.evidence)) {
					add("DDL·STATEMENT 이벤트 포함 · 스키마 변경 검토 필요")
				}
				continue
			}
			if !strings.Contains(tx.evidence, "COMMIT/*!*/;") {
				return nil, fmt.Errorf("binlog 트랜잭션 종료 미확인")
			}
			id := fmt.Sprintf("%s:%d", log.Name, tx.start)
			found[id] = true
			selected := !tx.at.After(at) && !excluded[id]
			if excluded[id] {
				skippedAny = true
			}
			names := []string{}
			seen := map[string]bool{}
			for _, c := range source {
				if !seen[c.table] {
					names = append(names, c.table)
					seen[c.table] = true
				}
				if selected && skippedAny {
					add("제외 트랜잭션 이후 변경 · 업무 의존성 검토 필요")
				}
				if _, ok := counts[c.table]; !ok {
					add("백업에 없는 테이블 변경 · 스키마 검토 필요")
				}
				if selected {
					switch c.action {
					case "INSERT INTO":
						counts[c.table]++
					case "DELETE FROM":
						counts[c.table]--
					}
				}
			}
			if selected && len(source) != len(tx.changes) {
				add("여러 스키마에 걸친 트랜잭션 · 복구 범위 검토 필요")
			}
			timeline = append(timeline, map[string]any{"id": id, "requestId": id, "kind": map[bool]string{true: "INCLUDED", false: "EXCLUDED"}[selected], "at": tx.at.Format(time.RFC3339Nano), "tables": strings.Join(names, ", "), "changes": len(source), "start": tx.start, "end": tx.end})
			if selected {
				ranges = append(ranges, LogRange{log.Name, tx.start, tx.end})
			}
		}
	}
	for id := range excluded {
		if !found[id] {
			return nil, fmt.Errorf("제외 트랜잭션 미확인: %s", id)
		}
	}
	expected := map[string]string{"technical": "통과"}
	for table, count := range counts {
		if count < 0 {
			add("기대 행 수 계산 오류")
		}
		expected["rows:"+table] = strconv.FormatInt(count, 10)
	}
	return map[string]any{"purpose": input.Purpose, "incidentAt": input.At, "requestId": "", "expectations": expected, "transactions": timeline, "ranges": ranges, "blockers": blockers, "excludedTransactions": input.Excluded}, nil
}
