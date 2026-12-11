package domain

// AgentInfo는 등록 시 전송할 호스트 정보와 에이전트 버전을 나타냅니다.
type AgentInfo struct {
	AgentName    string
	Hostname     string
	IPAddress    string
	OSName       string
	Architecture string
	AgentVersion string
}
