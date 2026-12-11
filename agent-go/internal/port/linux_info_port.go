package port

import (
	"context"

	"db-fleetops-agent/internal/domain"
)

// LinuxInfoPort는 등록과 하트비트에 사용할 호스트 식별 정보와 플랫폼 정보를 수집합니다.
type LinuxInfoPort interface {
	// CollectAgentInfo는 호스트 식별 정보와 플랫폼 정보를 반환하며, 수집에 실패하면 오류를 반환합니다.
	CollectAgentInfo(
		ctx context.Context,
	) (domain.AgentInfo, error)
}
