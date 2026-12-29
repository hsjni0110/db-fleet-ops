package workload

import (
	"context"
	"database/sql"
	"fmt"
)

const maxExplainRows = 128
const maxExplainBytes = 1 << 20

// explainSelect는 제한된 읽기 전용 트랜잭션에서 일반 실행 계획만 읽는다. 수치는 추정값이다.
func explainSelect(ctx context.Context, tx *sql.Tx, query string) ([]map[string]*string, error) {
	rows, err := tx.QueryContext(ctx, "EXPLAIN FORMAT=TRADITIONAL "+query)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	columns, err := rows.Columns()
	if err != nil {
		return nil, err
	}
	result := []map[string]*string{}
	totalBytes := 0
	for rows.Next() {
		if len(result) >= maxExplainRows {
			return nil, fmt.Errorf("EXPLAIN result exceeds %d rows", maxExplainRows)
		}
		values := make([]sql.NullString, len(columns))
		targets := make([]any, len(columns))
		for i := range values {
			targets[i] = &values[i]
		}
		if err = rows.Scan(targets...); err != nil {
			return nil, err
		}
		entry := map[string]*string{}
		for i, name := range columns {
			entry[name] = nil
			if values[i].Valid {
				value := values[i].String
				totalBytes += len(value)
				entry[name] = &value
			}
		}
		if totalBytes > maxExplainBytes {
			return nil, fmt.Errorf("EXPLAIN result exceeds byte limit")
		}
		result = append(result, entry)
	}
	return result, rows.Err()
}
