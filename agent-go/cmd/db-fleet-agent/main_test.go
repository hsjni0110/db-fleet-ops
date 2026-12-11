package main

import (
	"context"
	"testing"
)

func TestDockerFailureDoesNotCancelHostRegistration(t *testing.T) {
	called := false
	host, available, err := prepareHost(context.Background(), func(ctx context.Context) (string, error) { return "", context.DeadlineExceeded }, func(ctx context.Context, daemon string) (string, error) {
		called = true
		if ctx.Err() != nil {
			t.Fatal("등록 context 만료")
		}
		if daemon != "" {
			t.Fatal("미확인 daemon 전송")
		}
		return "stable-host", nil
	})
	if err != nil || host != "stable-host" || available || !called {
		t.Fatalf("독립 등록 실패: %s %t %v", host, available, err)
	}
}
