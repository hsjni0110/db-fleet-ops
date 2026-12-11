package port

import (
	"context"

	"db-fleetops-agent/internal/domain"
)

// HeartbeatPort는 에이전트 생존 정보를 전송하고 통신 오류나 서버 오류를 반환합니다.
type HeartbeatPort interface {
	// SendHeartbeat는 인증된 에이전트의 생존 상태를 보고합니다.
	SendHeartbeat(
		ctx context.Context,
		agentInfo domain.AgentInfo,
	) error
}
