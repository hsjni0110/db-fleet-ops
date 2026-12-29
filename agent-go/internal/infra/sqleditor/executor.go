package sqleditor

import (
	"context"
	"database/sql"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"encoding/json"
	"errors"
	"fmt"
	"github.com/go-sql-driver/mysql"
	"os"
	"strconv"
	"strings"
	"time"
)

// Execute는 실행마다 새 연결을 만들며 root 비밀은 컨테이너 내부 파일에서만 읽는다.
func Execute(ctx context.Context, c Command) Report {
	start := time.Now()
	r := failure("")

	if ValidateSQL(c.SQL) != nil || !serviceUserPattern.MatchString(c.ServiceUsername) || !identifierPattern.MatchString(c.DatabaseName) {
		return failure("INVALID_SQL")
	}
	deadline := start.Add(30 * time.Second)
	if c.Deadline.Before(deadline) {
		deadline = c.Deadline
	}
	ctx, cancel := context.WithDeadline(ctx, deadline)
	defer cancel()
	password, err := os.ReadFile("/run/fleetops-root")
	if err != nil {
		return failure("ROOT_CREDENTIAL_UNAVAILABLE")
	}
	cfg := mysql.NewConfig()
	cfg.User = "root"
	cfg.Passwd = strings.TrimSuffix(string(password), "\n")
	cfg.Net = "tcp"
	cfg.Addr = "127.0.0.1:3306"
	cfg.DBName = c.DatabaseName
	cfg.Timeout = 3 * time.Second
	cfg.ReadTimeout = 30 * time.Second
	cfg.WriteTimeout = 30 * time.Second
	cfg.Params = map[string]string{"autocommit": "1", "sql_log_bin": "1"}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return failure("CONNECTION_FAILED")
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	conn, err := db.Conn(ctx)
	if err != nil {
		return failure("CONNECTION_FAILED")
	}
	defer conn.Close()
	var uuid string
	if err = conn.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&uuid); err != nil || !strings.EqualFold(uuid, c.ServerUUID) {
		return failure("SERVER_UUID_MISMATCH")
	}
	var connectionID uint64
	if err = conn.QueryRowContext(ctx, "SELECT CONNECTION_ID()").Scan(&connectionID); err != nil {
		return failure("CONNECTION_ID_UNAVAILABLE")
	}
	r = ExecuteOnConnection(ctx, conn, c)
	if !r.RuntimeStopped {
		r.RuntimeStopped = confirmConnectionStopped(cfg, connectionID)
	}
	r.Result.ElapsedMillis = time.Since(start).Milliseconds()
	return r
}

// ExecuteOnConnection은 원본 문자열 값과 NULL을 보존하고 JSON 크기로 결과 한도를 계산한다.
func ExecuteOnConnection(ctx context.Context, conn *sql.Conn, c Command) Report {
	r := failure("")
	// FleetOps 계정은 호스트 로컬이다. 계정 변경만 복제에서 제외하고 새 연결의 업무 SQL은 binlog=1을 유지한다.
	if localAccountStatement(c.SQL) {
		if _, err := conn.ExecContext(ctx, "SET SESSION sql_log_bin=0"); err != nil {
			return failure("EXECUTION_SETUP_FAILED")
		}
	}
	r.State = "SUCCEEDED"
	// mysql 드라이버의 QueryContext는 모든 문장을 한 번만 전송한다. 컬럼 없는 응답은 Exec 경로가 필요하다.
	keyword := statementKeyword(c.SQL)
	var err error
	switch keyword {
	case "SELECT", "SHOW", "EXPLAIN", "DESCRIBE", "DESC", "WITH", "TABLE", "VALUES", "CHECK", "CHECKSUM", "ANALYZE", "OPTIMIZE", "REPAIR", "HELP":
		var rows *sql.Rows
		rows, err = conn.QueryContext(ctx, c.SQL)
		if err == nil {
			r.Result, err = ReadRows(rows)
			closeErr := rows.Close()
			if err == nil {
				err = closeErr
			}
			if err == nil && ctx.Err() != nil {
				err = ctx.Err()
			}
		}
	default:
		var result sql.Result
		result, err = conn.ExecContext(ctx, c.SQL)
		if err == nil {
			if n, e := result.RowsAffected(); e == nil {
				v := strconv.FormatUint(uint64(n), 10)
				r.Result.AffectedRows = &v
			}
			if n, e := result.LastInsertId(); e == nil {
				v := strconv.FormatUint(uint64(n), 10)
				r.Result.LastInsertID = &v
			}
		}
	}
	r.Result.ExecutionStarted = true
	if err != nil {
		r.State = "FAILED"
		r.Result.ErrorCode = "SQL_ERROR"
		r.Result.ErrorMessage = err.Error()
		var mysqlError *mysql.MySQLError
		if ctx.Err() != nil || !errors.As(err, &mysqlError) {
			r.State = "REQUIRES_INSPECTION"
			r.RuntimeStopped = false
			r.Result.ErrorCode = "EXECUTION_UNCONFIRMED"
		}
	}
	if ctx.Err() == nil {
		rows, e := conn.QueryContext(ctx, "SHOW GRANTS FOR '"+strings.ReplaceAll(c.ServiceUsername, "'", "''")+"'@'%'")
		if e == nil {
			for rows.Next() {
				var g string
				if rows.Scan(&g) == nil {
					r.Result.ServiceGrants = append(r.Result.ServiceGrants, g)
				}
			}
			e = rows.Err()
			rows.Close()
			if e == nil {
				r.Result.HACompatible = agentmysql.ServiceGrantsCompatible(r.Result.ServiceGrants, c.DatabaseName, c.ServiceUsername)
			}
		}
	}
	boundResult(&r.Result)
	return r
}

// 권한과 오류 문자열도 전체 결과 크기 제한에 포함한다. 불완전 권한은 호환으로 보고하지 않는다.
func boundResult(r *Result) {
	encoded, _ := json.Marshal(r)
	for len(encoded) > 1<<20 && len(r.Rows) > 0 {
		r.Rows = r.Rows[:len(r.Rows)-1]
		r.Truncated = true
		encoded, _ = json.Marshal(r)
	}
	if len(encoded) > 1<<20 {
		r.ServiceGrants = []string{}
		r.HACompatible = false
		r.ErrorMessage = "결과 메타데이터 크기 제한"
		r.Truncated = true
		encoded, _ = json.Marshal(r)
	}
	if len(encoded) > 1<<20 {
		r.Columns = []Column{}
		r.ErrorCode = "RESULT_METADATA_TOO_LARGE"
	}
}
func firstKeyword(s string) string {
	for {
		s = strings.TrimSpace(s)
		if strings.HasPrefix(s, "(") {
			s = s[1:]
			continue
		}
		if strings.HasPrefix(s, "/*") {
			i := strings.Index(s, "*/")
			if i < 0 {
				return ""
			}
			s = s[i+2:]
			continue
		}
		if strings.HasPrefix(s, "#") || strings.HasPrefix(s, "--") {
			i := strings.IndexByte(s, '\n')
			if i < 0 {
				return ""
			}
			s = s[i+1:]
			continue
		}
		break
	}
	i := 0
	for i < len(s) && ((s[i] >= 'a' && s[i] <= 'z') || (s[i] >= 'A' && s[i] <= 'Z')) {
		i++
	}
	return strings.ToUpper(s[:i])
}
func ReadRows(rows *sql.Rows) (Result, error) {
	r := failure("").Result
	types, err := rows.ColumnTypes()
	if err != nil {
		return r, err
	}
	for _, c := range types {
		r.Columns = append(r.Columns, Column{Name: c.Name(), Type: c.DatabaseTypeName()})
	}
	metadata, _ := json.Marshal(r)
	used := len(metadata)
	if used > 1<<20 {
		return failure("RESULT_METADATA_TOO_LARGE").Result, fmt.Errorf("결과 메타데이터 제한")
	}
	for rows.Next() {
		if len(r.Rows) >= 1000 {
			r.Truncated = true
			break
		}
		values := make([]sql.NullString, len(types))
		dest := make([]any, len(types))
		for i := range values {
			dest[i] = &values[i]
		}
		if err := rows.Scan(dest...); err != nil {
			return r, err
		}
		row := make([]*string, len(values))
		for i, v := range values {
			if v.Valid {
				s := v.String
				row[i] = &s
			}
		}
		b, _ := json.Marshal(row)
		if used+len(b)+1 > (1<<20)-4096 {
			r.Truncated = true
			break
		}
		used += len(b) + 1
		r.Rows = append(r.Rows, row)
	}
	return r, rows.Err()
}

// 별도 root 연결로 실행 세션을 종료하고 PROCESSLIST에서 사라졌는지 확인한다. 효과의 성공 여부는 여전히 미확정이다.
func confirmConnectionStopped(cfg *mysql.Config, id uint64) bool {
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
	defer cancel()
	observer, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return false
	}
	defer observer.Close()
	var count int
	query := "SELECT COUNT(*) FROM information_schema.PROCESSLIST WHERE ID = ?"
	if err = observer.QueryRowContext(ctx, query, id).Scan(&count); err != nil {
		return false
	}
	if count == 0 {
		return true
	}
	if _, err = observer.ExecContext(ctx, "KILL CONNECTION "+strconv.FormatUint(id, 10)); err != nil {
		return false
	}
	for ctx.Err() == nil {
		if err = observer.QueryRowContext(ctx, query, id).Scan(&count); err != nil {
			return false
		}
		if count == 0 {
			return true
		}
		select {
		case <-ctx.Done():
			return false
		case <-time.After(20 * time.Millisecond):
		}
	}
	return false
}

// CTE 본문 내부 SELECT를 건너뛰고 최상위 DML 종류를 찾는다.
func statementKeyword(s string) string {
	first := firstKeyword(s)
	if first != "WITH" {
		return first
	}
	depth := 0
	for i := 0; i < len(s); {
		if s[i] == '#' || (s[i] == '-' && i+2 < len(s) && s[i+1] == '-' && s[i+2] <= 32) {
			for i < len(s) && s[i] != '\n' {
				i++
			}
			continue
		}
		if s[i] == '/' && i+1 < len(s) && s[i+1] == '*' {
			j := strings.Index(s[i+2:], "*/")
			if j < 0 {
				return first
			}
			i += j + 4
			continue
		}
		if s[i] == '\'' || s[i] == '"' || s[i] == '`' {
			q := s[i]
			i++
			for i < len(s) {
				if s[i] == q {
					i++
					if i < len(s) && s[i] == q {
						i++
						continue
					}
					break
				}
				i++
			}
			continue
		}
		if s[i] == '(' {
			depth++
			i++
			continue
		}
		if s[i] == ')' {
			depth--
			i++
			continue
		}
		if (s[i] >= 'a' && s[i] <= 'z') || (s[i] >= 'A' && s[i] <= 'Z') {
			j := i + 1
			for j < len(s) && ((s[j] >= 'a' && s[j] <= 'z') || (s[j] >= 'A' && s[j] <= 'Z') || s[j] == '_') {
				j++
			}
			word := strings.ToUpper(s[i:j])
			i = j
			if depth == 0 {
				switch word {
				case "SELECT", "UPDATE", "DELETE", "INSERT", "REPLACE":
					return word
				}
			}
			continue
		}
		i++
	}
	return first
}
