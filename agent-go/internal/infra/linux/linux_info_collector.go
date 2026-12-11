package linux

import (
	"context"
	"net"
	"os"
	"runtime"

	"db-fleetops-agent/internal/domain"
)

// LinuxInfoCollector는 설정된 에이전트 이름 및 버전과 함께 호스트 식별 정보를 수집합니다.
type LinuxInfoCollector struct {
	agentName    string
	agentVersion string
}

// NewLinuxInfoCollector는 호스트 메타데이터에 사용할 에이전트 이름과 버전을 설정합니다.
func NewLinuxInfoCollector(
	agentName string,
	agentVersion string,
) *LinuxInfoCollector {
	return &LinuxInfoCollector{
		agentName:    agentName,
		agentVersion: agentVersion,
	}
}

// CollectAgentInfo는 호스트 이름과 플랫폼을 읽으며, 루프백이 아닌 IPv4 주소를 구할 수 없으면 "unknown"을 사용합니다.
func (c *LinuxInfoCollector) CollectAgentInfo(
	ctx context.Context,
) (domain.AgentInfo, error) {
	hostname, err := os.Hostname()

	if err != nil {
		return domain.AgentInfo{}, err
	}

	return domain.AgentInfo{
		AgentName:    c.agentName,
		Hostname:     hostname,
		IPAddress:    firstNonLoopbackIP(),
		OSName:       runtime.GOOS,
		Architecture: runtime.GOARCH,
		AgentVersion: c.agentVersion,
	}, nil
}

func firstNonLoopbackIP() string {
	interfaces, err := net.Interfaces()

	if err != nil {
		return "unknown"
	}

	for _, networkInterface := range interfaces {
		addresses, err := networkInterface.Addrs()

		if err != nil {
			continue
		}

		for _, address := range addresses {
			ipNet, ok := address.(*net.IPNet)

			if !ok {
				continue
			}

			ip := ipNet.IP

			if ip == nil || ip.IsLoopback() {
				continue
			}

			ipv4 := ip.To4()

			if ipv4 == nil {
				continue
			}

			return ipv4.String()
		}
	}

	return "unknown"
}
