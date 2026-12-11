package domain

// AgentState는 재시작 후에도 유지할 등록 식별자와 비밀 토큰을 저장합니다.
type AgentState struct {
	AgentID    int64  `json:"agentId"`
	AgentToken string `json:"agentToken"`
}

// IsEmpty는 에이전트 ID 또는 인증 토큰이 누락되었는지 반환합니다.
func (s AgentState) IsEmpty() bool {
	return s.AgentID == 0 || s.AgentToken == ""
}
