package replication

import (
	"context"
	"errors"
	"testing"
	"time"
)

func TestActiveWriteTransactionTimeoutAbortsTransition(t *testing.T) {
	db, source, _ := sourceFixture(t)
	transaction, err := db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer transaction.Rollback()
	if _, err = transaction.Exec("INSERT INTO orders.pause_probe VALUES(601)"); err != nil {
		t.Fatal(err)
	}
	started := time.Now()
	err = waitForWriteTransactions(context.Background(), source.RuntimeID)
	if !errors.Is(err, ErrWriteDrainTimeout) {
		t.Fatalf("미완료 쓰기를 남긴 전환 대기 결과: %v", err)
	}
	if elapsed := time.Since(started); elapsed < 29*time.Second || elapsed > 32*time.Second {
		t.Fatalf("30초 대기 예산 위반: %s", elapsed)
	}
	// 대기가 실패해도 기존 업무 연결과 트랜잭션은 그대로 완료할 수 있어야 한다.
	if err = transaction.Commit(); err != nil {
		t.Fatalf("기존 업무 트랜잭션 손상: %v", err)
	}
	var count int
	if err = db.QueryRow("SELECT COUNT(*) FROM orders.pause_probe WHERE id=601").Scan(&count); err != nil || count != 1 {
		t.Fatalf("중단 후 기존 업무 데이터 누락: %d %v", count, err)
	}
	var readOnly int
	if err = db.QueryRow("SELECT @@global.super_read_only").Scan(&readOnly); err != nil || readOnly != 0 {
		t.Fatalf("대기 중 원본 쓰기 상태 변경: %d %v", readOnly, err)
	}
}

func TestCommittedWriteAllowsTransitionPreparation(t *testing.T) {
	db, source, _ := sourceFixture(t)
	transaction, err := db.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer transaction.Rollback()
	if _, err = transaction.Exec("INSERT INTO orders.pause_probe VALUES(602)"); err != nil {
		t.Fatal(err)
	}
	completed := make(chan error, 1)
	go func() { completed <- waitForWriteTransactions(context.Background(), source.RuntimeID) }()
	select {
	case err = <-completed:
		t.Fatalf("업무 쓰기 완료 전에 대기가 종료됨: %v", err)
	case <-time.After(time.Second):
	}
	if err = transaction.Commit(); err != nil {
		t.Fatal(err)
	}
	select {
	case err = <-completed:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(4 * time.Second):
		t.Fatal("업무 쓰기 종료 후에도 대기가 끝나지 않음")
	}
}
