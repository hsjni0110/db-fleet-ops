package port

// AgentIdentityPort는 이후 제어 서버 요청의 인증에 사용할 식별 정보를 설정합니다.
type AgentIdentityPort interface {
	// SetAgentIdentity는 에이전트를 등록하지 않고 이후 요청에 사용할 인증 정보를 설정합니다.
	SetAgentIdentity(
		agentID int64,
		agentToken string,
	)
}
