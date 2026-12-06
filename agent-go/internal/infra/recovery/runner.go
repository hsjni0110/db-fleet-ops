// Package recovery restores verified MySQL backups without schema-specific assumptions.
package recovery

import (
	"bytes"
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	mysqlDriver "github.com/go-sql-driver/mysql"
	"os"
	"os/exec"
	"path/filepath"
	"reflect"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

const image = "mysql:8.0-debian"

type Position struct {
	File     string `json:"file"`
	Position int    `json:"position"`
}
type Rule struct {
	Code          string `json:"code"`
	Name          string `json:"name"`
	Query         string `json:"query"`
	TimeoutMillis int64  `json:"timeoutMillis"`
}
type Backup struct {
	SourceServerUUID string           `json:"sourceServerUuid"`
	Rules            []Rule           `json:"rules"`
	JobID            int64            `json:"jobId"`
	TaskID           int64            `json:"taskId"`
	File             string           `json:"file"`
	Checksum         string           `json:"checksum"`
	CreatedAt        string           `json:"createdAt"`
	Position         Position         `json:"position"`
	Tables           map[string]int64 `json:"tables"`
}
type Request struct {
	DatabaseID   int64          `json:"databaseId"`
	DatabaseName string         `json:"databaseName"`
	Schema       string         `json:"schema"`
	Host         string         `json:"host"`
	Port         int            `json:"port"`
	Username     string         `json:"username"`
	Password     string         `json:"password"`
	Action       string         `json:"action"`
	Purpose      string         `json:"purpose"`
	IncidentAt   string         `json:"incidentAt"`
	RequestID    string         `json:"requestId"`
	CandidateID  string         `json:"candidateId"`
	Plan         map[string]any `json:"plan"`
	Backup       Backup         `json:"backup"`
	Excluded     []string       `json:"excludedTransactions"`
}
type Runner struct{ BackupDirectory string }
type logFile struct {
	Name     string `json:"name"`
	Checksum string `json:"checksum"`
	Start    int    `json:"start"`
	End      int    `json:"end"`
}
type manifest struct {
	Host         string    `json:"host"`
	Port         int       `json:"port"`
	ID           string    `json:"id"`
	DatabaseID   int64     `json:"databaseId"`
	DatabaseName string    `json:"databaseName"`
	Schema       string    `json:"schema"`
	ServerUUID   string    `json:"serverUuid"`
	CapturedAt   string    `json:"capturedAt"`
	Backup       Backup    `json:"backup"`
	Logs         []logFile `json:"logs"`
}

func hash(data []byte) string { s := sha256.Sum256(data); return hex.EncodeToString(s[:]) }
func docker(ctx context.Context, data []byte, args ...string) ([]byte, error) {
	cmd := exec.CommandContext(ctx, "docker", args...)
	cmd.Stdin = bytes.NewReader(data)
	out, err := cmd.Output()
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("Agent 실행 오류 · Docker·복구 DB 연결 및 권한 확인 필요")
	}
	return out, nil
}
func quote(name string) string { return "`" + strings.ReplaceAll(name, "`", "``") + "`" }
func candidate(id string) (string, error) {
	if !regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`).MatchString(id) {
		return "", fmt.Errorf("복구 인스턴스 ID 오류")
	}
	return "fleetops-recovery-" + id, nil
}
func (r Runner) root() string { return filepath.Join(r.BackupDirectory, "recovery") }
func (r Runner) backupFile(b Backup) ([]byte, error) {
	root, err := filepath.Abs(r.BackupDirectory)
	if err != nil {
		return nil, err
	}
	path, err := filepath.EvalSymlinks(b.File)
	if err != nil {
		return nil, fmt.Errorf("백업 파일 조회 실패")
	}
	rel, err := filepath.Rel(root, path)
	if err != nil || rel == ".." || strings.HasPrefix(rel, ".."+string(filepath.Separator)) {
		return nil, fmt.Errorf("Agent 백업 경로 불일치")
	}
	data, err := os.ReadFile(path)
	if err != nil || hash(data) != b.Checksum {
		return nil, fmt.Errorf("백업 체크섬 불일치")
	}
	return data, nil
}
func sourceDB(ctx context.Context, req Request) (*sql.DB, error) {
	cfg := mysqlDriver.NewConfig()
	cfg.User = req.Username
	cfg.Passwd = req.Password
	cfg.Net = "tcp"
	cfg.Addr = fmt.Sprintf("%s:%d", req.Host, req.Port)
	cfg.DBName = req.Schema
	cfg.Timeout = 5 * time.Second
	cfg.ReadTimeout = 30 * time.Second
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return nil, fmt.Errorf("원본 DB 연결 설정 오류")
	}
	if err = db.PingContext(ctx); err != nil {
		db.Close()
		return nil, fmt.Errorf("원본 DB 연결·권한 확인 필요")
	}
	return db, nil
}
func remoteDefaults(req Request) (string, error) {
	f, err := os.CreateTemp("", "recovery-client-*.cnf")
	if err != nil {
		return "", err
	}
	esc := func(s string) string {
		return strings.NewReplacer("\\", "\\\\", "\"", "\\\"", "\n", "\\n", "\r", "\\r").Replace(s)
	}
	_, err = fmt.Fprintf(f, "[client]\nhost=\"%s\"\nport=%d\nuser=\"%s\"\npassword=\"%s\"\n", esc(req.Host), req.Port, esc(req.Username), esc(req.Password))
	f.Close()
	if err != nil {
		os.Remove(f.Name())
		return "", err
	}
	return f.Name(), nil
}
func (r Runner) capture(ctx context.Context, req Request) (manifest, error) {
	m := manifest{Host: req.Host, Port: req.Port, DatabaseID: req.DatabaseID, DatabaseName: req.DatabaseName, Schema: req.Schema, Backup: req.Backup, Logs: []logFile{}}
	if req.Backup.JobID == 0 || req.Backup.Position.File == "" || len(req.Backup.Tables) == 0 {
		return m, fmt.Errorf("검증된 백업·binlog 좌표 필수")
	}
	if _, err := r.backupFile(req.Backup); err != nil {
		return m, err
	}
	db, err := sourceDB(ctx, req)
	if err != nil {
		return m, err
	}
	defer db.Close()
	var format string
	if err = db.QueryRowContext(ctx, "SELECT @@server_uuid,@@binlog_format").Scan(&m.ServerUUID, &format); err != nil || format != "ROW" {
		return m, fmt.Errorf("ROW binlog 설정·조회 권한 필요")
	}
	var last Position
	var a, b, c string
	if err = db.QueryRowContext(ctx, "SHOW MASTER STATUS").Scan(&last.File, &last.Position, &a, &b, &c); err != nil {
		return m, fmt.Errorf("binlog 좌표 조회 실패")
	}
	if m.ServerUUID == "" || m.ServerUUID != req.Backup.SourceServerUUID {
		return m, fmt.Errorf("백업·binlog 원본 서버 UUID 불일치")
	}
	m.CapturedAt = time.Now().UTC().Format(time.RFC3339Nano)
	rows, err := db.QueryContext(ctx, "SHOW BINARY LOGS")
	if err != nil {
		return m, fmt.Errorf("binlog 목록 조회 실패")
	}
	defer rows.Close()
	columns, _ := rows.Columns()
	names := []string{}
	found := false
	ended := false
	for rows.Next() {
		vals := make([]sql.RawBytes, len(columns))
		ptrs := make([]any, len(columns))
		for i := range vals {
			ptrs[i] = &vals[i]
		}
		if err = rows.Scan(ptrs...); err != nil {
			return m, err
		}
		name := string(vals[0])
		if name == req.Backup.Position.File {
			found = true
		}
		if found && !ended {
			names = append(names, name)
		}
		if name == last.File {
			ended = true
		}
	}
	if err = rows.Err(); err != nil {
		return m, err
	}
	if !found || !ended {
		return m, fmt.Errorf("백업 이후 binlog 누락")
	}
	if err = os.MkdirAll(r.root(), 0700); err != nil {
		return m, err
	}
	folder, err := os.MkdirTemp(r.root(), "archive-")
	if err != nil {
		return m, err
	}
	m.ID = filepath.Base(folder)
	committed := false
	defer func() {
		if !committed {
			os.RemoveAll(folder)
		}
	}()
	defaults, err := remoteDefaults(req)
	if err != nil {
		return m, err
	}
	defer os.Remove(defaults)
	for _, name := range names {
		if !regexp.MustCompile(`^[A-Za-z0-9_.-]+$`).MatchString(name) {
			return m, fmt.Errorf("binlog 파일명 오류")
		}
		cmd := exec.CommandContext(ctx, "mysqlbinlog", "--defaults-extra-file="+defaults, "--read-from-remote-server", "--raw", "--verify-binlog-checksum", "--result-file="+folder+string(filepath.Separator), name)
		if err = cmd.Run(); err != nil {
			return m, fmt.Errorf("원본 binlog 수집 실패 · REPLICATION SLAVE 권한 확인 필요")
		}
		path := filepath.Join(folder, name)
		if name == last.File {
			if err = os.Truncate(path, int64(last.Position)); err != nil {
				return m, err
			}
		}
		data, err := os.ReadFile(path)
		if err != nil {
			return m, err
		}
		start := 4
		if name == req.Backup.Position.File {
			start = req.Backup.Position.Position
		}
		if start > len(data) {
			return m, fmt.Errorf("백업 binlog 좌표 범위 오류")
		}
		m.Logs = append(m.Logs, logFile{name, hash(data), start, len(data)})
	}
	encoded, _ := json.Marshal(m)
	if err = os.WriteFile(filepath.Join(folder, "manifest.json"), encoded, 0600); err != nil {
		return m, err
	}
	committed = true
	return m, nil
}
func (r Runner) decode(ctx context.Context, m manifest) ([]DecodedLog, error) {
	out := []DecodedLog{}
	for _, log := range m.Logs {
		path := filepath.Join(r.root(), m.ID, log.Name)
		data, err := os.ReadFile(path)
		if err != nil || hash(data) != log.Checksum {
			return nil, fmt.Errorf("binlog 체크섬 불일치")
		}
		decoded, err := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--base64-output=DECODE-ROWS", "-vv", path).Output()
		if err != nil {
			return nil, fmt.Errorf("binlog 해석·체크섬 검사 실패")
		}
		boundaries := map[int]bool{len(data): true}
		for _, v := range regexp.MustCompile(`(?m)^# at (\d+)$`).FindAllStringSubmatch(string(decoded), -1) {
			n, _ := strconv.Atoi(v[1])
			boundaries[n] = true
		}
		if !boundaries[log.Start] {
			return nil, fmt.Errorf("백업 binlog 시작 경계 불일치")
		}
		for _, tx := range transactions(string(decoded)) {
			if !boundaries[tx.end] {
				return nil, fmt.Errorf("binlog 트랜잭션 불연속")
			}
		}
		out = append(out, DecodedLog{log.Name, string(decoded), log.Start, log.End})
	}
	return out, nil
}
func catalog(m manifest) map[string]any {
	names := []string{}
	for _, log := range m.Logs {
		names = append(names, log.Name)
	}
	return map[string]any{"available": true, "backup": map[string]any{"jobId": m.Backup.JobID, "label": fmt.Sprintf("백업 #%d", m.Backup.JobID), "verification": "백업 검증 통과"}, "rangeFrom": m.Backup.CreatedAt, "rangeTo": m.CapturedAt, "continuity": true, "logFile": strings.Join(names, ", "), "message": "담당 Agent 백업·binlog", "schema": m.Schema, "supportedPurposes": []string{"INSPECT", "RESUME_SERVICE"}}
}
func (r Runner) makePlan(ctx context.Context, req Request, m manifest) (map[string]any, error) {
	at, err := time.Parse(time.RFC3339Nano, req.IncidentAt)
	if err != nil {
		return nil, fmt.Errorf("복구 시각 형식 오류")
	}
	from, err := time.Parse(time.RFC3339Nano, m.Backup.CreatedAt)
	if err != nil {
		return nil, err
	}
	to, _ := time.Parse(time.RFC3339Nano, m.CapturedAt)
	if at.Before(from) || at.After(to) {
		return nil, fmt.Errorf("백업·binlog 복구 가능 구간 이탈")
	}
	logs, err := r.decode(ctx, m)
	if err != nil {
		return nil, err
	}
	p, err := Plan(PlanInput{Schema: req.Schema, Purpose: req.Purpose, At: req.IncidentAt, Excluded: req.Excluded, Tables: m.Backup.Tables, Logs: logs})
	if err != nil {
		return nil, err
	}
	for key, value := range catalog(m) {
		if key != "available" && key != "message" {
			p[key] = value
		}
	}
	p["archiveId"] = m.ID
	p["backupSource"] = m.Backup
	p["schema"] = m.Schema
	p["serverUuid"] = m.ServerUUID
	// Technical verification is never represented as business approval.
	for _, rule := range m.Backup.Rules {
		p["expectations"].(map[string]string)["rule:"+rule.Code] = "0"
	}
	if req.Purpose == "RESUME_SERVICE" && len(m.Backup.Rules) == 0 {
		p["blockers"] = append(p["blockers"].([]string), "서비스 전환 승인 기준 미등록 · 시점 데이터 조회 가능")
	}
	return p, nil
}
func (r Runner) artifacts(ctx context.Context, req Request) (manifest, error) {
	var m manifest
	id, _ := req.Plan["archiveId"].(string)
	if !regexp.MustCompile(`^archive-[0-9]+$`).MatchString(id) {
		return m, fmt.Errorf("복구 아카이브 식별자 오류")
	}
	data, err := os.ReadFile(filepath.Join(r.root(), id, "manifest.json"))
	if err != nil {
		return m, fmt.Errorf("복구 아카이브 조회 실패")
	}
	if json.Unmarshal(data, &m) != nil {
		return m, fmt.Errorf("복구 아카이브 형식 오류")
	}
	if m.Host != req.Host || m.Port != req.Port || m.ID != id || m.DatabaseID != req.DatabaseID || m.DatabaseName != req.DatabaseName || m.Schema != req.Schema || !reflect.DeepEqual(m.Backup, req.Backup) {
		return m, fmt.Errorf("DB·백업 매핑 변경")
	}
	if _, err = r.backupFile(m.Backup); err != nil {
		return m, err
	}
	req.Purpose, _ = req.Plan["purpose"].(string)
	req.IncidentAt, _ = req.Plan["incidentAt"].(string)
	raw, _ := json.Marshal(req.Plan["excludedTransactions"])
	_ = json.Unmarshal(raw, &req.Excluded)
	current, err := r.makePlan(ctx, req, m)
	if err != nil {
		return m, err
	}
	encoded, _ := json.Marshal(current)
	var normalized map[string]any
	_ = json.Unmarshal(encoded, &normalized)
	if !reflect.DeepEqual(normalized, req.Plan) || len(current["blockers"].([]string)) > 0 {
		return m, fmt.Errorf("계획 근거 변경 · 계획 재생성 필요")
	}
	return m, nil
}
func mysql(ctx context.Context, name, schema, query string, data []byte) ([]byte, error) {
	args := []string{"exec", "-i", name, "mysql", "-uroot", "--batch", "--skip-column-names", "--binary-mode", schema}
	if query != "" {
		args = append(args, "-e", query)
	}
	return docker(ctx, data, args...)
}
func (r Runner) Execute(ctx context.Context, req Request) (map[string]any, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	if req.Action == "catalog" || req.Action == "plan" {
		m, err := r.capture(ctx, req)
		if err != nil {
			return nil, err
		}
		if req.Action == "catalog" {
			defer os.RemoveAll(filepath.Join(r.root(), m.ID))
			if _, err = r.decode(ctx, m); err != nil {
				return nil, err
			}
			return catalog(m), nil
		}
		return r.makePlan(ctx, req, m)
	}
	name, err := candidate(req.CandidateID)
	if err != nil {
		return nil, err
	}
	m, err := r.artifacts(ctx, req)
	if err != nil {
		return map[string]any{"error": err.Error(), "invalidated": true}, nil
	}
	switch req.Action {
	case "restore":
		_, err = docker(ctx, nil, "run", "-d", "--name", name, "--label", "db-fleetops.recovery=true", "--label", fmt.Sprintf("db-fleetops.database-id=%d", req.DatabaseID), "--network", "none", "--platform", "linux/amd64", "--memory", "1g", "--cpus", "1", "-e", "MYSQL_ALLOW_EMPTY_PASSWORD=yes", "-e", "MYSQL_DATABASE="+req.Schema, image, "--skip-log-bin")
		if err != nil {
			return nil, err
		}
		ready := false
		for i := 0; i < 90; i++ {
			if _, err = mysql(ctx, name, req.Schema, "SELECT 1", nil); err == nil {
				ready = true
				break
			}
			select {
			case <-ctx.Done():
				return nil, ctx.Err()
			case <-time.After(time.Second):
			}
		}
		if !ready {
			return nil, fmt.Errorf("복구 인스턴스 시작 실패")
		}
		data, err := r.backupFile(req.Backup)
		if err != nil {
			return nil, err
		}
		if _, err = mysql(ctx, name, req.Schema, "", data); err != nil {
			return nil, err
		}
	case "replay":
		if _, err = docker(ctx, nil, "exec", name, "mkdir", "/tmp/fleetops-replay-started"); err != nil {
			return nil, fmt.Errorf("binlog 중복 재생 차단 · 신규 인스턴스 복구 필요")
		}
		raw, _ := json.Marshal(req.Plan["ranges"])
		var spans []LogRange
		if json.Unmarshal(raw, &spans) != nil {
			return nil, fmt.Errorf("binlog 범위 오류")
		}
		for _, span := range spans {
			sql, err := exec.CommandContext(ctx, "mysqlbinlog", "--verify-binlog-checksum", "--database="+req.Schema, fmt.Sprintf("--start-position=%d", span.Start), fmt.Sprintf("--stop-position=%d", span.End), filepath.Join(r.root(), m.ID, span.File)).Output()
			if err != nil {
				return nil, fmt.Errorf("binlog 재생 SQL 생성 실패")
			}
			if _, err = mysql(ctx, name, req.Schema, "", sql); err != nil {
				return nil, err
			}
		}
		if _, err = mysql(ctx, name, req.Schema, "DROP USER IF EXISTS 'fleetops_recovery_check'@'localhost'; CREATE USER 'fleetops_recovery_check'@'localhost'; GRANT SELECT ON "+quote(req.Schema)+".* TO 'fleetops_recovery_check'@'localhost'; SET GLOBAL super_read_only=ON", nil); err != nil {
			return nil, err
		}
	case "verify":
		return verify(ctx, name, req)
	default:
		return nil, fmt.Errorf("미지원 복구 Task")
	}
	return map[string]any{"candidateId": req.CandidateID}, nil
}
func verify(ctx context.Context, name string, req Request) (map[string]any, error) {
	identity, err := mysql(ctx, name, req.Schema, "SELECT @@server_uuid,@@super_read_only", nil)
	if err != nil {
		return nil, err
	}
	if !strings.HasSuffix(strings.TrimSpace(string(identity)), "\t1") {
		return map[string]any{"error": "복구 인스턴스 쓰기 허용 상태 · 검증 무효", "invalidated": true}, nil
	}
	checks := []map[string]any{}
	snapshots := map[string]string{}
	tables := []string{}
	for table := range req.Backup.Tables {
		tables = append(tables, table)
	}
	sort.Strings(tables)
	for _, table := range tables {
		count, err := mysql(ctx, name, req.Schema, "SELECT COUNT(*) FROM "+quote(table), nil)
		if err != nil {
			return nil, err
		}
		checks = append(checks, map[string]any{"key": "rows:" + table, "label": table + " 행 수", "actual": strings.TrimSpace(string(count))})
		columns, err := mysql(ctx, name, req.Schema, "SHOW COLUMNS FROM "+quote(table), nil)
		if err != nil {
			return nil, err
		}
		expressions := []string{}
		for _, line := range strings.Split(strings.TrimSpace(string(columns)), "\n") {
			field := strings.Split(line, "\t")[0]
			expressions = append(expressions, "IF("+quote(field)+" IS NULL,NULL,HEX(CAST("+quote(field)+" AS BINARY)))")
		}
		data, err := mysql(ctx, name, req.Schema, "SELECT JSON_ARRAY("+strings.Join(expressions, ",")+") FROM "+quote(table), nil)
		if err != nil {
			return nil, err
		}
		definition, err := mysql(ctx, name, req.Schema, "SHOW CREATE TABLE "+quote(table), nil)
		if err != nil {
			return nil, err
		}
		snapshots["schema:"+table] = string(definition)
		lines := strings.Split(string(data), "\n")
		sort.Strings(lines)
		snapshots[table] = strings.Join(lines, "\n")
		result, err := mysql(ctx, name, req.Schema, "CHECK TABLE "+quote(table), nil)
		if err != nil || !strings.Contains(string(result), "\tstatus\tOK") {
			return nil, fmt.Errorf("테이블 무결성 검사 실패: %s", table)
		}
	}
	for _, rule := range req.Backup.Rules {
		value, ruleErr := verifyRule(ctx, name, req.Schema, rule)
		check := map[string]any{"key": "rule:" + rule.Code, "label": rule.Name, "actual": value}
		if ruleErr != nil {
			check["error"] = ruleErr.Error()
			check["actual"] = nil
		}
		checks = append(checks, check)
	}
	checks = append(checks, map[string]any{"key": "technical", "label": "테이블 무결성", "actual": "통과"})
	encoded, _ := json.Marshal(map[string]any{"identity": string(identity), "data": snapshots})
	return map[string]any{"candidateId": req.CandidateID, "fingerprint": hash(encoded), "checks": checks}, nil
}

var countQuery = regexp.MustCompile(`(?is)^SELECT\s+COUNT\s*\(`)
var unsafeQuery = regexp.MustCompile(`(?is);|--|#|/\*|\b(INTO|OUTFILE|DUMPFILE|LOAD_FILE|SLEEP|BENCHMARK|GET_LOCK|RELEASE_LOCK|FOR\s+UPDATE|LOCK\s+IN)\b`)

func validateRuleQuery(query string) error {
	if len(query) > 8000 || !countQuery.MatchString(strings.TrimSpace(query)) || unsafeQuery.MatchString(query) {
		return fmt.Errorf("SELECT COUNT(*) 단일 쿼리 필요")
	}
	return nil
}
func verifyRule(ctx context.Context, name, schema string, rule Rule) (string, error) {
	query := strings.TrimSpace(rule.Query)
	if err := validateRuleQuery(query); err != nil {
		return "", err
	}
	timeout := rule.TimeoutMillis
	if timeout <= 0 || timeout > 30000 {
		timeout = 5000
	}
	ctx, cancel := context.WithTimeout(ctx, time.Duration(timeout+1000)*time.Millisecond)
	defer cancel()
	statement := fmt.Sprintf("SET SESSION MAX_EXECUTION_TIME=%d; START TRANSACTION READ ONLY; %s; ROLLBACK", timeout, query)
	output, err := docker(ctx, nil, "exec", name, "mysql", "-ufleetops_recovery_check", "--batch", "--skip-column-names", "--binary-mode", schema, "-e", statement)
	if err != nil {
		return "", fmt.Errorf("규칙 SQL 실행 실패. 구문, 테이블, 컬럼 및 실행 시간 확인 필요")
	}
	value := strings.TrimSpace(string(output))
	count, err := strconv.ParseInt(value, 10, 64)
	if err != nil || count < 0 {
		return "", fmt.Errorf("0 이상 정수 한 개 반환 필요")
	}
	return value, nil
}
