package routing

import (
	"strings"
	"testing"
)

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
