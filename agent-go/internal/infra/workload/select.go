package workload

import (
	"context"
	"database/sql"
	"fmt"
	"time"
)

func validateSelectSpec(spec Spec) error {
	if err := ValidateSelect(spec.Query); err != nil {
		return err
	}
	if err := spec.Options.Validate(); err != nil {
		return err
	}
	if spec.QueryTimeoutSeconds < 1 || spec.QueryTimeoutSeconds > 30 {
		return fmt.Errorf("조회 제한 시간은 1~30초입니다")
	}
	return nil
}

// runSelect의 미리보기는 SQL 준비와 일반 EXPLAIN을 수행한다. EXPLAIN ANALYZE는 실행하지 않는다.
func runSelect(ctx context.Context, db *sql.DB, cmd Command, out string) Report {
	if err := validateSelectSpec(cmd.Spec); err != nil {
		return Report{State: "FAILED", Reason: err.Error()}
	}
	if cmd.Kind == "PREVIEW" {
		check, cancel := context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
		tx, err := db.BeginTx(check, &sql.TxOptions{ReadOnly: true})
		if err != nil {
			return Report{State: "FAILED", Reason: err.Error()}
		}
		defer tx.Rollback()
		if err = verifyReadIdentity(check, tx, cmd.Endpoint.ServerUUID); err != nil {
			return Report{State: "FAILED", Reason: err.Error()}
		}
		stmt, err := tx.PrepareContext(check, cmd.Spec.Query)
		if err != nil {
			return Report{State: "FAILED", Reason: err.Error()}
		}
		stmt.Close()
		result := map[string]any{"sql": cmd.Spec.Query, "estimatedTransactions": int64(cmd.Spec.Options.TPS) * int64(cmd.Spec.Options.DurationSeconds), "blockedReasons": []string{}, "rows": []any{}}
		plan, explainErr := explainSelect(check, tx, cmd.Spec.Query)
		if explainErr != nil {
			result["explainError"] = explainErr.Error()
		} else {
			result["explain"] = plan
		}
		return Report{State: "SUCCEEDED", Result: result}
	}
	if cmd.Kind != "RUN" {
		return Report{State: "FAILED", Reason: "unsupported operation"}
	}
	result := executeRequests(ctx, db, cmd.Spec.Options, func(ctx context.Context, n int64) requestOutcome {
		return selectRequest(ctx, db, cmd.Spec, cmd.Endpoint.ServerUUID, n)
	}, func(r Result) { _ = checkpointReport(out, Report{State: "RUNNING", Result: r}) })
	state := "SUCCEEDED"
	if ctx.Err() != nil {
		state = "STOPPED"
	}
	return Report{State: state, Result: result}
}

func verifyReadIdentity(ctx context.Context, tx *sql.Tx, expected string) error {
	if expected == "" {
		return nil
	}
	var actual string
	if err := tx.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&actual); err != nil {
		return err
	}
	if actual != expected {
		return fmt.Errorf("Replica server_uuid mismatch: expected=%s actual=%s", expected, actual)
	}
	return nil
}

// selectRequest는 결과를 행 단위로 소비한다. ReadBytes는 프로토콜 오버헤드를 제외한 값 바이트 수다.
func selectRequest(ctx context.Context, db *sql.DB, spec Spec, expected string, n int64) requestOutcome {
	ctx, cancel := context.WithTimeout(ctx, time.Duration(spec.QueryTimeoutSeconds)*time.Second)
	defer cancel()
	result := requestOutcome{state: "failed"}
	fail := func(err error, phase string) requestOutcome {
		result.failure = errorSample(err, phase, n+1)
		return result
	}
	tx, err := db.BeginTx(ctx, &sql.TxOptions{ReadOnly: true})
	if err != nil {
		return fail(err, "CONNECT")
	}
	defer tx.Rollback()
	if _, err = tx.ExecContext(ctx, fmt.Sprintf("SET SESSION max_execution_time = %d", spec.QueryTimeoutSeconds*1000)); err != nil {
		return fail(err, "SESSION")
	}
	if err = tx.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&result.serverUUID); err != nil {
		return fail(err, "IDENTITY")
	}
	if expected != "" && result.serverUUID != expected {
		return fail(fmt.Errorf("Replica server_uuid mismatch: expected=%s actual=%s", expected, result.serverUUID), "IDENTITY")
	}
	rows, err := tx.QueryContext(ctx, spec.Query)
	if err != nil {
		return fail(err, "SELECT")
	}
	defer rows.Close()
	columns, err := rows.Columns()
	if err != nil {
		return fail(err, "FETCH")
	}
	values := make([]sql.RawBytes, len(columns))
	targets := make([]any, len(columns))
	for i := range values {
		targets[i] = &values[i]
	}
	for rows.Next() {
		if err = rows.Scan(targets...); err != nil {
			return fail(err, "FETCH")
		}
		result.readRows++
		for _, value := range values {
			result.readBytes += int64(len(value))
		}
	}
	if err = rows.Err(); err != nil {
		return fail(err, "FETCH")
	}
	result.state = "read"
	return result
}
