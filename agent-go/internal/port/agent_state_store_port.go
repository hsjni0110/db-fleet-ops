package port

import (
	"context"

	"db-fleetops-agent/internal/domain"
)

// AgentStateStorePort는 등록 인증 정보를 읽고 저장하며, 저장된 식별자가 없으면 빈 상태로 나타냅니다.
type AgentStateStorePort interface {
	// Load는 저장된 인증 정보를 반환하며, 없으면 빈 상태를 반환합니다.
	Load(
		ctx context.Context,
	) (domain.AgentState, error)

	// Save는 인증 정보를 저장하고 저장 중 발생한 오류를 반환합니다.
	Save(
		ctx context.Context,
		state domain.AgentState,
	) error
}
