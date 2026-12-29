package workload

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	mysql "github.com/go-sql-driver/mysql"
	"net"
	"os"
	"os/signal"
	"path/filepath"
	"sync"
	"syscall"
	"time"
)

// RunFile은 제한된 요청 파일을 읽고 결과를 원자적으로 저장한다.
func RunFile(ctx context.Context, path string) error {
	ctx, stopSignal := signal.NotifyContext(ctx, syscall.SIGUSR1)
	defer stopSignal()
	wait, stop := context.WithTimeout(ctx, 15*time.Second)
	defer stop()
	var data []byte
	var err error
	for {
		data, err = os.ReadFile(path)
		if err == nil {
			break
		}
		select {
		case <-wait.Done():
			return fmt.Errorf("request unavailable")
		case <-time.After(50 * time.Millisecond):
		}
	}
	if len(data) > 2<<20 {
		return fmt.Errorf("request too large")
	}
	var cmd Command
	if err = json.Unmarshal(data, &cmd); err != nil {
		return fmt.Errorf("invalid request")
	}
	_ = os.Remove(path)
	out := filepath.Join(filepath.Dir(path), "result.json")
	report := Report{State: "FAILED", Reason: "runner validation failed"}
	defer func() { _ = checkpointReport(out, report) }()
	if cmd.Deadline.IsZero() || !cmd.Deadline.After(time.Now()) || cmd.Deadline.After(time.Now().Add(10*time.Minute)) {
		return nil
	}
	ctx, cancel := context.WithDeadline(ctx, cmd.Deadline)
	defer cancel()
	cfg := mysql.NewConfig()
	cfg.User = cmd.Endpoint.Username
	cfg.Passwd = cmd.Endpoint.Password
	cfg.Net = "tcp"
	cfg.Addr = net.JoinHostPort(cmd.Endpoint.Host, fmt.Sprint(cmd.Endpoint.Port))
	cfg.Timeout = 5 * time.Second
	cfg.ReadTimeout = 35 * time.Second
	cfg.DBName = cmd.Spec.DatabaseName
	cfg.WriteTimeout = 5 * time.Second
	cfg.Params = map[string]string{"time_zone": "'+00:00'", "sql_mode": "'STRICT_ALL_TABLES,NO_ZERO_DATE,NO_ZERO_IN_DATE,ERROR_FOR_DIVISION_BY_ZERO'"}
	db, err := sql.Open("mysql", cfg.FormatDSN())
	if err != nil {
		return nil
	}
	defer db.Close()
	db.SetMaxOpenConns(32)
	db.SetMaxIdleConns(32)
	if cmd.Kind == "INSPECT" {
		result, e := Inspect(ctx, db, cmd.Spec)
		if e != nil {
			report.Reason = e.Error()
			return nil
		}
		report = Report{State: "SUCCEEDED", Result: result}
		return nil
	}
	if cmd.Spec.Operation == "SELECT" {
		report = runSelect(ctx, db, cmd, out)
		return nil
	}
	schema, err := ReadSchema(ctx, db, cmd.Spec.DatabaseName, cmd.Spec.TableName)
	if err != nil {
		report.Reason = "schema inspection failed"
		return nil
	}
	g, err := NewGenerator(schema, cmd.Spec, cmd.ID)
	if err != nil {
		report.Reason = err.Error()
		if cmd.Kind == "PREVIEW" {
			report.Result = map[string]any{"schema": schema, "blockedReasons": []string{err.Error()}, "rows": []any{}}
		}
		return nil
	}
	if cmd.Kind == "PREVIEW" {
		rows := []map[string]any{}
		for i := int64(0); i < 10; i++ {
			_, row, e := g.Row(i)
			if e != nil {
				report.Reason = e.Error()
				return nil
			}
			rows = append(rows, row)
		}
		n := int64(cmd.Spec.Options.TPS) * int64(cmd.Spec.Options.DurationSeconds)
		report = Report{State: "SUCCEEDED", Result: map[string]any{"schema": schema, "sql": g.SQL, "rows": rows, "estimatedTransactions": n, "estimatedRows": n * int64(cmd.Spec.Options.RowsPerTransaction), "blockedReasons": []string{}}}
		return nil
	}
	if cmd.Kind != "RUN" || cmd.Spec.Fingerprint == "" {
		return nil
	}
	result := Execute(ctx, db, g, func(r Result) { _ = checkpointReport(out, Report{State: "RUNNING", Result: r}) })
	state := "SUCCEEDED"
	if ctx.Err() != nil {
		state = "STOPPED"
	}
	if result.Unknown > 0 {
		state = "REQUIRES_INSPECTION"
	}
	report = Report{State: state, Result: result}
	return nil
}
func checkpointReport(path string, r Report) error {
	b, err := json.Marshal(r)
	if err != nil {
		return err
	}
	if len(b) > 480<<10 {
		r = Report{State: "FAILED", Reason: "결과가 보고 크기 제한을 초과했습니다", Result: map[string]any{}}
	}
	return atomicJSON(path, r)
}
func atomicJSON(path string, v any) error {
	b, err := json.Marshal(v)
	if err != nil {
		return err
	}
	f, err := os.OpenFile(path+".tmp", os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	if _, err = f.Write(b); err == nil {
		err = f.Sync()
	}
	ce := f.Close()
	if err != nil {
		return err
	}
	if ce != nil {
		return ce
	}
	if err = os.Rename(path+".tmp", path); err != nil {
		return err
	}
	dir, err := os.Open(filepath.Dir(path))
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}
func errorCode(err error) string {
	var e *mysql.MySQLError
	if errors.As(err, &e) {
		return fmt.Sprintf("MYSQL_%d", e.Number)
	}
	if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, context.Canceled) {
		return "TIMEOUT_OR_CANCELLED"
	}
	return "CONNECTION_OR_DRIVER"
}

// 드라이버 오류 원문을 보존하고 SQLSTATE와 요청 위치를 함께 기록한다.
func errorSample(err error, phase string, requestNumber int64) *ErrorSample {
	sample := &ErrorSample{Code: errorCode(err), Phase: phase, RequestNumber: requestNumber, Message: err.Error()}
	var mysqlError *mysql.MySQLError
	if errors.As(err, &mysqlError) {
		if mysqlError.SQLState[0] != 0 {
			sample.SQLState = string(mysqlError.SQLState[:])
		}
	}
	return sample
}

func transaction(ctx context.Context, db *sql.DB, g *Generator, n int64) (string, *ErrorSample) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	tx, err := db.BeginTx(ctx, nil)
	if err != nil {
		return "failed", errorSample(err, "CONNECT", n+1)
	}
	defer tx.Rollback()
	stmt, err := tx.PrepareContext(ctx, g.SQL)
	if err != nil {
		return "failed", errorSample(err, "PREPARE", n+1)
	}
	defer stmt.Close()
	for i := 0; i < g.Spec.Options.RowsPerTransaction; i++ {
		args, _, e := g.Row(n*int64(g.Spec.Options.RowsPerTransaction) + int64(i))
		if e != nil {
			return "failed", &ErrorSample{Code: "GENERATOR", Phase: "GENERATE", RequestNumber: n + 1, Message: e.Error()}
		}
		if _, e = stmt.ExecContext(ctx, args...); e != nil {
			return "failed", errorSample(e, "INSERT", n+1)
		}
	}
	if err = tx.Commit(); err != nil {
		return "unknown", errorSample(err, "COMMIT", n+1)
	}
	return "committed", nil
}

// Execute는 동시 연결 수만큼만 대기시키고 밀린 도착 요청을 재실행하지 않는다.
func Execute(ctx context.Context, db *sql.DB, g *Generator, checkpoint func(Result)) Result {
	return executeRequests(ctx, db, g.Spec.Options, func(ctx context.Context, n int64) requestOutcome {
		state, failure := transaction(ctx, db, g, n)
		return requestOutcome{state: state, failure: failure}
	}, checkpoint)
}

type requestOutcome struct {
	state               string
	failure             *ErrorSample
	readRows, readBytes int64
	serverUUID          string
}

// executeRequests는 도착률·동시성·중지·집계를 담당하며 SQL 실행 방식에는 의존하지 않는다.
func executeRequests(ctx context.Context, db *sql.DB, o Options, request func(context.Context, int64) requestOutcome, checkpoint func(Result)) Result {
	db.SetMaxOpenConns(o.Concurrency)
	start := time.Now()
	end := start.Add(time.Duration(o.DurationSeconds) * time.Second)
	total := int64(o.TPS) * int64(o.DurationSeconds)
	r := Result{Errors: map[string]int64{}, ServedBy: map[string]int64{}}
	hist := make([]int64, 60001)
	var mu sync.Mutex
	var wg sync.WaitGroup
	jobs := make(chan int64, o.Concurrency)
	snapshot := func() Result {
		mu.Lock()
		defer mu.Unlock()
		s := r
		s.ErrorSamples = append([]ErrorSample(nil), r.ErrorSamples...)
		s.ServedBy = map[string]int64{}
		for uuid, count := range r.ServedBy {
			s.ServedBy[uuid] = count
		}
		s.Errors = map[string]int64{}
		for k, v := range r.Errors {
			s.Errors[k] = v
		}
		s.ElapsedSeconds = time.Since(start).Seconds()
		if s.ElapsedSeconds > 0 {
			s.ActualTPS = float64(s.Committed) / s.ElapsedSeconds
			s.ActualQPS = float64(s.CompletedQueries) / s.ElapsedSeconds
		}
		count := r.Committed + r.CompletedQueries + r.Failed + r.Unknown
		percentile := func(p int64) float64 {
			target := (count*p + 99) / 100
			var acc int64
			for i, n := range hist {
				acc += n
				if acc >= target && target > 0 {
					return float64(i)
				}
			}
			return 0
		}
		s.P50 = percentile(50)
		s.P95 = percentile(95)
		s.P99 = percentile(99)
		return s
	}
	for i := 0; i < o.Concurrency; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for n := range jobs {
				if ctx.Err() != nil || time.Now().After(end) {
					mu.Lock()
					r.NotStarted++
					mu.Unlock()
					continue
				}
				mu.Lock()
				r.Attempted++
				mu.Unlock()
				t := time.Now()
				outcome := request(ctx, n)
				state, failure := outcome.state, outcome.failure
				ms := time.Since(t).Milliseconds()
				if ms > 60000 {
					ms = 60000
				}
				mu.Lock()
				hist[ms]++
				if outcome.serverUUID != "" {
					r.ServedBy[outcome.serverUUID]++
				}
				r.ReadRows += outcome.readRows
				r.ReadBytes += outcome.readBytes
				switch state {
				case "read":
					r.CompletedQueries++
				case "committed":
					r.Committed++
					r.InsertedRows += int64(o.RowsPerTransaction)
				case "unknown":
					r.Unknown++
				default:
					r.Failed++
				}
				if failure != nil {
					// 오류 코드별 최초 관측만 보존해 부하 크기와 관계없이 보고 크기를 제한한다.
					if r.Errors[failure.Code] == 0 && len(r.ErrorSamples) < 10 {
						r.ErrorSamples = append(r.ErrorSamples, *failure)
					}
					r.Errors[failure.Code]++
				}
				mu.Unlock()
			}
		}()
	}
	ticker := time.NewTicker(time.Second / time.Duration(o.TPS))
	defer ticker.Stop()
	next := int64(0)
	// 첫 도착은 t=0이며, 취소된 실행에는 요청을 넣지 않는다.
	if ctx.Err() == nil {
		jobs <- 0
		next = 1
	}
	last := start
loop:
	for next < total {
		select {
		case <-ctx.Done():
			break loop
		case now := <-ticker.C:
			due := int64(now.Sub(start)) * int64(o.TPS) / int64(time.Second)
			if due >= total {
				due = total - 1
			}
			if due < next {
				continue
			}
			if due > next {
				mu.Lock()
				r.NotStarted += due - next
				mu.Unlock()
				next = due
			}
			select {
			case jobs <- next:
			default:
				mu.Lock()
				r.NotStarted++
				mu.Unlock()
			}
			next++
			if now.Sub(last) >= time.Second {
				checkpoint(snapshot())
				last = now
			}
		}
	}
	mu.Lock()
	r.NotStarted += total - next
	mu.Unlock()
	close(jobs)
	wg.Wait()
	// 빠른 마지막 요청 뒤에도 관측 구간을 채워 실제 TPS의 분모를 보존한다.
	if remaining := time.Until(end); remaining > 0 && ctx.Err() == nil {
		timer := time.NewTimer(remaining)
		select {
		case <-ctx.Done():
		case <-timer.C:
		}
		timer.Stop()
	}
	r.Complete = true
	return snapshot()
}
