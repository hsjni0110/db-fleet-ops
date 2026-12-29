package workload

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"regexp"
	"strings"
)

func quote(s string) string { return "`" + strings.ReplaceAll(s, "`", "``") + "`" }

// Inspect는 서비스 계정으로 보이는 DB·테이블 목록을 읽는다.
func Inspect(ctx context.Context, db *sql.DB, spec Spec) (map[string]any, error) {
	result := map[string]any{"databases": []string{}, "tables": []any{}}
	rows, err := db.QueryContext(ctx, "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA ORDER BY SCHEMA_NAME")
	if err != nil {
		return nil, err
	}
	var names []string
	for rows.Next() {
		var n string
		if err = rows.Scan(&n); err != nil {
			rows.Close()
			return nil, err
		}
		names = append(names, n)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	result["databases"] = names
	if spec.DatabaseName == "" {
		return result, nil
	}
	found := false
	for _, n := range names {
		if n == spec.DatabaseName {
			found = true
		}
	}
	if !found {
		return nil, fmt.Errorf("database unavailable")
	}
	rows, err = db.QueryContext(ctx, "SELECT TABLE_NAME, COALESCE(ENGINE,'') FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_TYPE='BASE TABLE' ORDER BY TABLE_NAME", spec.DatabaseName)
	if err != nil {
		return nil, err
	}
	tables := []map[string]string{}
	found = false
	for rows.Next() {
		var n, e string
		if err = rows.Scan(&n, &e); err != nil {
			rows.Close()
			return nil, err
		}
		tables = append(tables, map[string]string{"name": n, "engine": e})
		if n == spec.TableName {
			found = true
		}
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return nil, err
	}
	result["tables"] = tables
	if spec.TableName == "" {
		return result, nil
	}
	if !found {
		return nil, fmt.Errorf("table unavailable")
	}
	var s Schema
	if spec.Operation == "SELECT" {
		s, err = readQuerySchema(ctx, db, spec.DatabaseName, spec.TableName)
	} else {
		s, err = ReadSchema(ctx, db, spec.DatabaseName, spec.TableName)
	}
	if err == nil {
		result["schema"] = s
	}
	return result, err
}

// ReadSchema는 메타데이터와 DDL을 읽어 실행 차단 사유와 fingerprint를 만든다.
func ReadSchema(ctx context.Context, db *sql.DB, database, table string) (Schema, error) {
	s := Schema{DatabaseName: database, TableName: table, Columns: []Column{}, Indexes: []Index{}, ForeignKeys: []ForeignKey{}, Checks: []Check{}, Triggers: []Trigger{}, BlockedReasons: []string{}}
	err := db.QueryRowContext(ctx, "SELECT ENGINE FROM information_schema.TABLES WHERE TABLE_SCHEMA=? AND TABLE_NAME=? AND TABLE_TYPE='BASE TABLE'", database, table).Scan(&s.Engine)
	if err != nil {
		return s, err
	}
	rows, err := db.QueryContext(ctx, "SELECT COLUMN_NAME,DATA_TYPE,COLUMN_TYPE,IS_NULLABLE,COLUMN_DEFAULT,EXTRA,CHARACTER_MAXIMUM_LENGTH,NUMERIC_PRECISION,NUMERIC_SCALE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION", database, table)
	if err != nil {
		return s, err
	}
	for rows.Next() {
		var c Column
		var nullable string
		if err = rows.Scan(&c.Name, &c.DataType, &c.ColumnType, &nullable, &c.DefaultValue, &c.Extra, &c.MaxLength, &c.Precision, &c.Scale); err != nil {
			rows.Close()
			return s, err
		}
		c.Nullable = nullable == "YES"
		s.Columns = append(s.Columns, c)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return s, err
	}
	rows, err = db.QueryContext(ctx, "SELECT INDEX_NAME,NON_UNIQUE,COLUMN_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY INDEX_NAME,SEQ_IN_INDEX", database, table)
	if err != nil {
		return s, err
	}
	for rows.Next() {
		var n string
		var non int
		var c sql.NullString
		if err = rows.Scan(&n, &non, &c); err != nil {
			rows.Close()
			return s, err
		}
		if !c.Valid {
			s.BlockedReasons = append(s.BlockedReasons, "함수 기반 인덱스는 지원하지 않습니다")
		}
		if len(s.Indexes) == 0 || s.Indexes[len(s.Indexes)-1].Name != n {
			s.Indexes = append(s.Indexes, Index{Name: n, Unique: non == 0, Columns: []string{}})
		}
		i := len(s.Indexes) - 1
		s.Indexes[i].Columns = append(s.Indexes[i].Columns, c.String)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return s, err
	}
	rows, err = db.QueryContext(ctx, "SELECT CONSTRAINT_NAME,COLUMN_NAME,REFERENCED_TABLE_SCHEMA,REFERENCED_TABLE_NAME,REFERENCED_COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE WHERE TABLE_SCHEMA=? AND TABLE_NAME=? AND REFERENCED_TABLE_NAME IS NOT NULL ORDER BY CONSTRAINT_NAME,ORDINAL_POSITION", database, table)
	if err != nil {
		return s, err
	}
	for rows.Next() {
		var n, c, rs, rt, rc string
		if err = rows.Scan(&n, &c, &rs, &rt, &rc); err != nil {
			rows.Close()
			return s, err
		}
		if len(s.ForeignKeys) == 0 || s.ForeignKeys[len(s.ForeignKeys)-1].Name != n {
			s.ForeignKeys = append(s.ForeignKeys, ForeignKey{Name: n, ReferencedSchema: rs, ReferencedTable: rt})
		}
		i := len(s.ForeignKeys) - 1
		s.ForeignKeys[i].Columns = append(s.ForeignKeys[i].Columns, c)
		s.ForeignKeys[i].ReferencedColumns = append(s.ForeignKeys[i].ReferencedColumns, rc)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return s, err
	}
	rows, err = db.QueryContext(ctx, "SELECT cc.CONSTRAINT_NAME,cc.CHECK_CLAUSE FROM information_schema.CHECK_CONSTRAINTS cc JOIN information_schema.TABLE_CONSTRAINTS tc ON cc.CONSTRAINT_SCHEMA=tc.CONSTRAINT_SCHEMA AND cc.CONSTRAINT_NAME=tc.CONSTRAINT_NAME WHERE tc.TABLE_SCHEMA=? AND tc.TABLE_NAME=? ORDER BY cc.CONSTRAINT_NAME", database, table)
	if err != nil {
		return s, err
	}
	for rows.Next() {
		var c Check
		if err = rows.Scan(&c.Name, &c.Clause); err != nil {
			rows.Close()
			return s, err
		}
		s.Checks = append(s.Checks, c)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return s, err
	}
	rows, err = db.QueryContext(ctx, "SELECT TRIGGER_NAME,EVENT_MANIPULATION,ACTION_STATEMENT FROM information_schema.TRIGGERS WHERE EVENT_OBJECT_SCHEMA=? AND EVENT_OBJECT_TABLE=? ORDER BY TRIGGER_NAME", database, table)
	if err != nil {
		return s, err
	}
	for rows.Next() {
		var t Trigger
		if err = rows.Scan(&t.Name, &t.Event, &t.Statement); err != nil {
			rows.Close()
			return s, err
		}
		s.Triggers = append(s.Triggers, t)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return s, err
	}
	if s.Engine != "InnoDB" {
		s.BlockedReasons = append(s.BlockedReasons, "InnoDB 테이블만 실행할 수 있습니다")
	}
	if len(s.Triggers) > 0 {
		s.BlockedReasons = append(s.BlockedReasons, "트리거가 수행하는 쓰기의 원자성을 확인할 수 없어 실행할 수 없습니다")
	}
	var triggerPrivileges int
	err = db.QueryRowContext(ctx, `SELECT COUNT(*) FROM (SELECT GRANTEE,PRIVILEGE_TYPE FROM information_schema.USER_PRIVILEGES UNION ALL SELECT GRANTEE,PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES WHERE TABLE_SCHEMA=? UNION ALL SELECT GRANTEE,PRIVILEGE_TYPE FROM information_schema.TABLE_PRIVILEGES WHERE TABLE_SCHEMA=? AND TABLE_NAME=?) p WHERE PRIVILEGE_TYPE='TRIGGER' AND GRANTEE=CONCAT(QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',1)),'@',QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',-1)))`, database, database, table).Scan(&triggerPrivileges)
	if err != nil {
		return s, err
	}
	if triggerPrivileges == 0 {
		s.BlockedReasons = append(s.BlockedReasons, "기존 서비스 계정에 TRIGGER 메타데이터 조회 권한이 없어 원자성을 확인할 수 없습니다. 권한은 자동으로 추가하지 않습니다.")
	}
	var ddlName, ddl string
	if err = db.QueryRowContext(ctx, "SHOW CREATE TABLE "+quote(database)+"."+quote(table)).Scan(&ddlName, &ddl); err != nil {
		return s, err
	}
	// 행 삽입으로 바뀌는 AUTO_INCREMENT 카운터는 구조 fingerprint에서 제외한다.
	ddl = regexp.MustCompile(` AUTO_INCREMENT=[0-9]+`).ReplaceAllString(ddl, "")
	b, _ := json.Marshal(struct {
		Schema Schema
		DDL    string
	}{s, ddl})
	sum := sha256.Sum256(b)
	s.Fingerprint = hex.EncodeToString(sum[:])
	return s, nil
}

// readQuerySchema는 조회에 불필요한 TRIGGER·쓰기 권한을 검사하지 않는다.
func readQuerySchema(ctx context.Context, db *sql.DB, database, table string) (Schema, error) {
	s := Schema{DatabaseName: database, TableName: table, Columns: []Column{}, Indexes: []Index{}, ForeignKeys: []ForeignKey{}, Checks: []Check{}, Triggers: []Trigger{}, BlockedReasons: []string{}}
	rows, err := db.QueryContext(ctx, "SELECT COLUMN_NAME,DATA_TYPE,COLUMN_TYPE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? ORDER BY ORDINAL_POSITION", database, table)
	if err != nil {
		return s, err
	}
	defer rows.Close()
	for rows.Next() {
		var c Column
		if err = rows.Scan(&c.Name, &c.DataType, &c.ColumnType); err != nil {
			return s, err
		}
		s.Columns = append(s.Columns, c)
	}
	if err = rows.Err(); err != nil {
		return s, err
	}
	rows.Close()
	indexes, err := db.QueryContext(ctx, "SELECT INDEX_NAME,NON_UNIQUE,COLUMN_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=? AND TABLE_NAME=? AND IS_VISIBLE='YES' ORDER BY INDEX_NAME,SEQ_IN_INDEX", database, table)
	if err != nil {
		return s, err
	}
	defer indexes.Close()
	for indexes.Next() {
		var name string
		var nonUnique int
		var column sql.NullString
		if err = indexes.Scan(&name, &nonUnique, &column); err != nil {
			return s, err
		}
		if len(s.Indexes) == 0 || s.Indexes[len(s.Indexes)-1].Name != name {
			s.Indexes = append(s.Indexes, Index{Name: name, Unique: nonUnique == 0, Columns: []string{}})
		}
		s.Indexes[len(s.Indexes)-1].Columns = append(s.Indexes[len(s.Indexes)-1].Columns, column.String)
	}
	return s, indexes.Err()
}
