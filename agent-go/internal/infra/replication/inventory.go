package replication

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"strconv"
	"strings"
)

const userSchemaPredicate = "table_schema NOT IN ('mysql','sys','information_schema','performance_schema')"

const unsupportedObjectCountQuery = `SELECT (SELECT COUNT(*) FROM information_schema.triggers WHERE trigger_schema NOT IN ('mysql','sys','information_schema','performance_schema')) + (SELECT COUNT(*) FROM information_schema.routines WHERE routine_schema NOT IN ('mysql','sys','information_schema','performance_schema')) + (SELECT COUNT(*) FROM information_schema.events WHERE event_schema NOT IN ('mysql','sys','information_schema','performance_schema'))`

type inventory struct {
	Schemas []string
	Tables  []table
}
type table struct {
	Schema, Name string
	PrimaryKey   []string
}

func collectInventory(ctx context.Context, db *sql.DB) (inventory, error) {
	var result inventory
	rows, err := db.QueryContext(ctx, "SELECT schema_name FROM information_schema.schemata WHERE schema_name NOT IN ('mysql','sys','information_schema','performance_schema') ORDER BY schema_name")
	if err != nil {
		return result, err
	}
	for rows.Next() {
		var name string
		if err = rows.Scan(&name); err != nil {
			rows.Close()
			return result, err
		}
		result.Schemas = append(result.Schemas, name)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return result, err
	}
	rows, err = db.QueryContext(ctx, "SELECT table_schema,table_name,COALESCE(engine,'') FROM information_schema.tables WHERE "+userSchemaPredicate+" ORDER BY table_schema,table_name")
	if err != nil {
		return result, err
	}
	for rows.Next() {
		var entry table
		var engine string
		if err = rows.Scan(&entry.Schema, &entry.Name, &engine); err != nil {
			rows.Close()
			return result, err
		}
		if engine != "InnoDB" {
			rows.Close()
			return result, fmt.Errorf("최초 seed 프로필은 InnoDB 기본 테이블만 지원합니다")
		}
		result.Tables = append(result.Tables, entry)
	}
	err = rows.Err()
	rows.Close()
	if err != nil {
		return result, err
	}
	if _, err := userSchemaSet(result.Schemas); err != nil {
		return result, err
	}
	var unsupported int
	err = db.QueryRowContext(ctx, unsupportedObjectCountQuery).Scan(&unsupported)
	if err != nil {
		return result, err
	}
	if unsupported != 0 {
		return result, fmt.Errorf("trigger/routine/event가 있는 원본은 최초 seed 프로필에서 지원하지 않습니다")
	}
	for i := range result.Tables {
		entry := &result.Tables[i]
		keys, err := db.QueryContext(ctx, "SELECT column_name FROM information_schema.statistics WHERE table_schema=? AND table_name=? AND index_name='PRIMARY' ORDER BY seq_in_index", entry.Schema, entry.Name)
		if err != nil {
			return result, err
		}
		for keys.Next() {
			var key string
			if err = keys.Scan(&key); err != nil {
				keys.Close()
				return result, err
			}
			entry.PrimaryKey = append(entry.PrimaryKey, key)
		}
		err = keys.Err()
		keys.Close()
		if err != nil {
			return result, err
		}
		if len(entry.PrimaryKey) == 0 {
			return result, fmt.Errorf("PK 없는 테이블은 정렬 기반 데이터 대조를 지원하지 않습니다")
		}
	}
	return result, nil
}

// fingerprint는 PK 순으로 읽은 각 값의 NULL 여부와 길이를 포함해 해시한다.
func fingerprint(ctx context.Context, db *sql.DB, entry table) (string, error) {
	keys := make([]string, len(entry.PrimaryKey))
	for i, key := range entry.PrimaryKey {
		keys[i] = identifier(key)
	}
	rows, err := db.QueryContext(ctx, "SELECT * FROM "+identifier(entry.Schema)+"."+identifier(entry.Name)+" ORDER BY "+strings.Join(keys, ","))
	if err != nil {
		return "", err
	}
	defer rows.Close()
	columns, err := rows.Columns()
	if err != nil {
		return "", err
	}
	values := make([]sql.RawBytes, len(columns))
	targets := make([]any, len(columns))
	for i := range values {
		targets[i] = &values[i]
	}
	hash := sha256.New()
	var size [8]byte
	for rows.Next() {
		if err = rows.Scan(targets...); err != nil {
			return "", err
		}
		for _, value := range values {
			if value == nil {
				hash.Write([]byte{0})
				continue
			}
			hash.Write([]byte{1})
			binary.BigEndian.PutUint64(size[:], uint64(len(value)))
			hash.Write(size[:])
			hash.Write(value)
		}
	}
	if err = rows.Err(); err != nil {
		return "", err
	}
	return hex.EncodeToString(hash.Sum(nil)), nil
}

// 일반 관리 계정에 보이지 않는 다른 스키마의 Event도 소유 컨테이너의 root 세션으로 확인한다.
func validateSourceObjects(ctx context.Context, container string) error {
	command := rootCommand(ctx, container, "mysql", "--batch", "--skip-column-names", "--connect-timeout=2")
	command.Stdin = strings.NewReader(unsupportedObjectCountQuery + ";")
	raw, err := command.Output()
	if err != nil {
		return fmt.Errorf("원본 전체 객체 범위 확인 실패")
	}
	count, err := strconv.Atoi(strings.TrimSpace(string(raw)))
	if err != nil || count != 0 {
		return fmt.Errorf("지원하지 않는 Trigger·Routine·Event가 있어 seed 생성을 차단합니다")
	}
	return nil
}
