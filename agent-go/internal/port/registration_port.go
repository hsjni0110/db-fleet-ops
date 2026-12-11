package port

import (
	"context"

	"db-fleetops-agent/internal/domain"
)

// RegistrationResult는 제어 서버가 발급한 식별자, 비밀 토큰, 등록 상태를 담습니다.
type RegistrationResult struct {
	AgentID    int64
	AgentToken string
	Status     string
}

// RegistrationPort는 호스트 정보를 등록하고 발급된 인증 식별자를 반환합니다.
type RegistrationPort interface {
	// RegisterAgent는 호스트 식별 정보를 전송하고 발급된 등록 인증 정보를 반환합니다.
	RegisterAgent(
		ctx context.Context,
		agentInfo domain.AgentInfo,
	) (RegistrationResult, error)
}
