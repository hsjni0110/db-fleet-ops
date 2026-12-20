package routing

import (
	"context"
	"db-fleetops-agent/internal/port"
	"strings"
	"testing"
	"time"
)

func TestRoutingLockRespectsTransitionDeadline(t *testing.T) {
	handler := &HAProxy{}
	handler.mu.Lock()
	defer handler.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 50*time.Millisecond)
	defer cancel()
	finished := make(chan error, 1)
	go func() { finished <- handler.Apply(ctx, port.RoutingDecision{}) }()
	select {
	case err := <-finished:
		if err != context.DeadlineExceeded {
			t.Fatalf("잠금 대기의 기한 만료가 전달되지 않음: %v", err)
		}
	case <-time.After(time.Second):
		t.Fatal("다른 라우팅 명령의 잠금 때문에 전환 기한을 초과함")
	}
}

func TestConfigurationStartsWithNoEligibleReadBackend(t *testing.T) {
	cfg := configuration()
	if strings.Contains(cfg, "server replica") {
		t.Fatal("검증 전 읽기 backend 포함")
	}
	if !strings.Contains(cfg, "bind :3306") || !strings.Contains(cfg, "bind :3307") {
		t.Fatal("쓰기·읽기 접속점 분리 누락")
	}
	if !strings.Contains(cfg, "disabled") {
		t.Fatal("Proxy 재시작 시 기본 비활성 누락")
	}
}

func TestUnchangedRoutingIsSuccessfulButErrorsAreRejected(t *testing.T) {
	if err := acceptedResponse("Already exists a server with the same name in backend.\n\nnothing changed\n", "ready"); err != nil {
		t.Fatal(err)
	}
	if err := acceptedResponse("No such server.\n", "ready"); err == nil {
		t.Fatal("읽기 편입 실패를 성공으로 처리했습니다")
	}
}
