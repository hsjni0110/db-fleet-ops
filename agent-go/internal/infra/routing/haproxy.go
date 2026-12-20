package routing

import (
	"archive/tar"
	"bytes"
	"context"
	"db-fleetops-agent/internal/port"
	"encoding/csv"
	"encoding/json"
	"fmt"
	"net"
	"net/url"
	"os/exec"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	firstProxyPort = 20000
	proxyPortPairs = 20000
)

const Image = "haproxy:3.2-alpine@sha256:eafff59d618230cbbfac285637a1d4e8320b44f36d5fafde41926e86b2bb126e"

var uuidPattern = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)

type HAProxy struct {
	HostID, Network, ControlPlaneURL string
	StateDirectory                   string
	mu                               sync.Mutex
	versions                         map[string]int64
}

type Resource struct {
	RuntimeID string `json:"runtimeId"`
	WritePort int    `json:"writePort"`
	ReadPort  int    `json:"readPort"`
}

// 다른 라우팅 작업의 종료를 기다리는 시간도 호출자의 실행 예산에 포함한다.
func (h *HAProxy) lock(ctx context.Context) error {
	const lockRetryInterval = 10 * time.Millisecond
	ticker := time.NewTicker(lockRetryInterval)
	defer ticker.Stop()
	for {
		if err := ctx.Err(); err != nil {
			return err
		}
		if h.mu.TryLock() {
			return nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-ticker.C:
		}
	}
}

func configuration() string {
	return `global
    stats socket ipv4@127.0.0.1:9999 level admin
    maxconn 2048
defaults
    mode tcp
    timeout connect 1s
    timeout check 1s
    timeout client 1h
    timeout server 1h
frontend writes
    bind :3306
    default_backend primary
frontend reads
    bind :3307
    default_backend replicas
backend primary
    server primary 127.0.0.1:3306 check inter 1s rise 1 fall 1 disabled
backend replicas
    balance roundrobin
    option httpchk
    http-check send meth GET uri-lf /api/clusters/replicas/%[srv_name]/readiness ver HTTP/1.1 hdr Host fleetops
    http-check expect status 200
`
}

func docker(ctx context.Context, args ...string) ([]byte, error) {
	data, err := exec.CommandContext(ctx, "docker", args...).Output()
	if err != nil {
		return nil, fmt.Errorf("Proxy Docker %s 실패", args[0])
	}
	return data, nil
}

func (h *HAProxy) Ensure(ctx context.Context, clusterID, existing string) (Resource, error) {
	if err := h.lock(ctx); err != nil {
		return Resource{}, err
	}
	defer h.mu.Unlock()
	if !uuidPattern.MatchString(clusterID) || h.HostID == "" || h.Network == "" {
		return Resource{}, fmt.Errorf("Proxy 소유권 입력 오류")
	}
	name := "fleetops-proxy-" + clusterID
	if existing != "" {
		if _, err := h.inspect(ctx, existing, clusterID, true); err != nil {
			return Resource{}, err
		}
		return ports(ctx, existing)
	}
	found, err := docker(ctx, "ps", "-a", "--filter", "name=^/"+name+"$", "--format", "{{.ID}}")
	if err != nil {
		return Resource{}, err
	}
	if strings.TrimSpace(string(found)) != "" {
		return Resource{}, fmt.Errorf("기존 Proxy 발견 · 실제 상태 대조 필요")
	}
	writePort, readPort := stablePorts(clusterID)
	raw, err := docker(ctx, "create", "--name", name, "--network", h.Network, "--restart=no", "--cpus", "0.25", "--memory", "134217728", "--label", "db-fleetops.host-id="+h.HostID, "--label", "db-fleetops.cluster-id="+clusterID, "--publish", fmt.Sprintf("127.0.0.1:%d:3306", writePort), "--publish", fmt.Sprintf("127.0.0.1:%d:3307", readPort), Image, "haproxy", "-W", "-db", "-f", "/usr/local/etc/haproxy/haproxy.cfg")
	if err != nil {
		return Resource{}, err
	}
	id := strings.TrimSpace(string(raw))
	result := Resource{RuntimeID: id}
	var archive bytes.Buffer
	writer := tar.NewWriter(&archive)
	config := configuration()
	if err = writer.WriteHeader(&tar.Header{Name: "haproxy.cfg", Mode: 0644, Size: int64(len(config))}); err != nil {
		return result, err
	}
	if _, err = writer.Write([]byte(config)); err != nil {
		return result, err
	}
	if err = writer.Close(); err != nil {
		return result, err
	}
	copy := exec.CommandContext(ctx, "docker", "cp", "-", id+":/usr/local/etc/haproxy/")
	copy.Stdin = &archive
	if err = copy.Run(); err != nil {
		return result, fmt.Errorf("Proxy 설정 전달 실패")
	}
	if _, err = docker(ctx, "start", id); err != nil {
		return result, err
	}
	return ports(ctx, id)
}

// 클러스터 ID로 고정 포트 쌍을 정한다. 충돌은 Docker가 거절하며 기존 경로를 바꾸지 않는다.
func stablePorts(clusterID string) (int, int) {
	prefix, _ := strconv.ParseUint(clusterID[:8], 16, 32)
	writePort := firstProxyPort + 2*int(prefix%proxyPortPairs)
	return writePort, writePort + 1
}

func ports(ctx context.Context, id string) (Resource, error) {
	result := Resource{RuntimeID: id}
	for port, target := range map[string]*int{"3306/tcp": &result.WritePort, "3307/tcp": &result.ReadPort} {
		raw, err := docker(ctx, "port", id, port)
		if err != nil {
			return result, err
		}
		endpoint := strings.TrimSpace(string(raw))
		host, value, err := net.SplitHostPort(endpoint)
		if err != nil || host != "127.0.0.1" {
			return result, fmt.Errorf("Proxy 공개 접속점 오류")
		}
		number, err := strconv.Atoi(value)
		if err != nil {
			return result, err
		}
		*target = number
	}
	return result, nil
}

func (h *HAProxy) inspect(ctx context.Context, runtimeID, identity string, proxy bool) (string, error) {
	raw, err := docker(ctx, "inspect", runtimeID)
	if err != nil {
		return "", err
	}
	var entries []struct {
		Config          struct{ Labels map[string]string }
		State           struct{ Running bool }
		NetworkSettings struct {
			Networks map[string]struct{ NetworkID, IPAddress string }
		}
	}
	if json.Unmarshal(raw, &entries) != nil || len(entries) != 1 {
		return "", fmt.Errorf("라우팅 대상 조회 실패")
	}
	entry := entries[0]
	label := "db-fleetops.instance-id"
	if proxy {
		label = "db-fleetops.cluster-id"
	}
	if entry.Config.Labels["db-fleetops.host-id"] != h.HostID || entry.Config.Labels[label] != identity || !entry.State.Running {
		return "", fmt.Errorf("라우팅 대상 소유권·실행 상태 불일치")
	}
	for name, network := range entry.NetworkSettings.Networks {
		if (name == h.Network || network.NetworkID == h.Network) && net.ParseIP(network.IPAddress) != nil {
			return network.IPAddress, nil
		}
	}
	return "", fmt.Errorf("전용 네트워크 주소 미확인")
}

func runtimeCommand(ctx context.Context, id string, commands ...string) (string, error) {
	command := exec.CommandContext(ctx, "docker", "exec", "-i", id, "nc", "-w", "1", "127.0.0.1", "9999")
	command.Stdin = strings.NewReader(strings.Join(commands, "; ") + "\n")
	output, err := command.Output()
	if err != nil {
		return "", fmt.Errorf("Proxy 관리 명령 응답 미확인")
	}
	text := string(output)
	if strings.Contains(text, "Unknown command") || strings.Contains(text, "Permission denied") {
		return "", fmt.Errorf("Proxy 관리 명령 거부")
	}
	return text, nil
}

func (h *HAProxy) Apply(ctx context.Context, decision port.RoutingDecision) error {
	if err := h.lock(ctx); err != nil {
		return err
	}
	defer h.mu.Unlock()
	if !uuidPattern.MatchString(decision.ClusterID) || !uuidPattern.MatchString(decision.InstanceID) || !uuidPattern.MatchString(decision.SourceInstanceID) {
		return fmt.Errorf("라우팅 식별 오류")
	}
	if decision.ProxyRuntimeID == "" {
		return nil
	}
	if h.versions == nil {
		h.versions = map[string]int64{}
	}
	if err := h.loadVersion(decision.ClusterID); err != nil {
		return err
	}
	if decision.TopologyVersion < h.versions[decision.ClusterID] {
		return fmt.Errorf("이전 topology 라우팅 명령 거부")
	}
	if _, err := h.inspect(ctx, decision.ProxyRuntimeID, decision.ClusterID, true); err != nil {
		return err
	}
	h.versions[decision.ClusterID] = decision.TopologyVersion
	if err := h.saveVersion(decision.ClusterID, decision.TopologyVersion); err != nil {
		return err
	}
	backend := "replicas/" + decision.InstanceID
	commands := []string{}
	if decision.PrimaryReady != nil {
		sourceIP, err := h.inspect(ctx, "fleetops-db-"+decision.SourceInstanceID, decision.SourceInstanceID, false)
		if *decision.PrimaryReady && err == nil {
			commands = append(commands, "set server primary/primary addr "+sourceIP+" port 3306", "set server primary/primary state ready")
		} else {
			commands = append(commands, "set server primary/primary state maint")
		}
	}
	switch decision.Mode {
	case "ready":
		replicaIP, err := h.inspect(ctx, "fleetops-db-"+decision.InstanceID, decision.InstanceID, false)
		if err != nil {
			return err
		}
		checkIP, checkPort, err := h.readinessAddress(ctx)
		if err != nil {
			return err
		}
		commands = append(commands, "add server "+backend+" "+replicaIP+":3306 check inter 1s rise 1 fall 1 on-marked-down shutdown-sessions disabled",
			"set server "+backend+" addr "+replicaIP+" port 3306", "set server "+backend+" check-addr "+checkIP+" port "+checkPort, "enable health "+backend, "set server "+backend+" state ready")
	case "drain":
		commands = append(commands, "set server "+backend+" state drain")
	case "maint":
		commands = append(commands, "set server "+backend+" state maint", "shutdown sessions server "+backend)
	default:
		return fmt.Errorf("허용되지 않은 라우팅 상태")
	}
	response, err := runtimeCommand(ctx, decision.ProxyRuntimeID, commands...)
	if err != nil {
		return err
	}
	return acceptedResponse(response, decision.Mode)
}

func (h *HAProxy) readinessAddress(ctx context.Context) (string, string, error) {
	endpoint, err := url.Parse(h.ControlPlaneURL)
	if err != nil || endpoint.Scheme != "http" || endpoint.Hostname() == "" || endpoint.User != nil || endpoint.RawQuery != "" || (endpoint.Path != "" && endpoint.Path != "/") {
		return "", "", fmt.Errorf("지원하지 않는 Controller readiness 주소")
	}
	port := endpoint.Port()
	if port == "" {
		port = "80"
	}
	addresses, err := net.DefaultResolver.LookupIPAddr(ctx, endpoint.Hostname())
	if err != nil {
		return "", "", fmt.Errorf("Controller readiness 주소 조회 실패")
	}
	for _, address := range addresses {
		if ipv4 := address.IP.To4(); ipv4 != nil {
			return ipv4.String(), port, nil
		}
	}
	return "", "", fmt.Errorf("Controller readiness IPv4 주소 없음")
}

func acceptedResponse(response, mode string) error {
	for _, line := range strings.Split(strings.TrimSpace(response), "\n") {
		line = strings.TrimSpace(line)
		if line == "" || line == "nothing changed" || strings.HasPrefix(line, "New server registered") || strings.HasPrefix(line, "Already exists a server") || strings.HasPrefix(line, "IP changed from") {
			continue
		}
		if mode == "maint" && strings.Contains(line, "No such server") {
			continue
		}
		return fmt.Errorf("Proxy 라우팅 명령이 수락되지 않았습니다")
	}
	return nil
}

// Drain은 기존 연결을 종료하지 않고 기다린다. 시간 초과 시 실제 자원을 제거하지 않는다.
func (h *HAProxy) Drain(ctx context.Context, decision port.RoutingDecision, timeout time.Duration, directSessions func(context.Context) (int, error)) (bool, error) {
	decision.Mode = "drain"
	if err := h.Apply(ctx, decision); err != nil {
		return false, err
	}
	deadline, stop := context.WithTimeout(ctx, timeout)
	defer stop()
	for {
		sessions, err := h.Sessions(deadline, decision.ProxyRuntimeID, decision.InstanceID)
		if err != nil {
			if deadline.Err() != nil && ctx.Err() == nil {
				return false, nil
			}
			return false, err
		}
		if directSessions != nil {
			direct, err := directSessions(deadline)
			if err != nil {
				if deadline.Err() != nil && ctx.Err() == nil {
					return false, nil
				}
				return false, err
			}
			sessions += direct
		}
		if sessions == 0 {
			return true, nil
		}
		select {
		case <-deadline.Done():
			return false, nil
		case <-time.After(200 * time.Millisecond):
		}
	}
}

func (h *HAProxy) Sessions(ctx context.Context, proxyID, instanceID string) (int, error) {
	text, err := runtimeCommand(ctx, proxyID, "show stat")
	if err != nil {
		return 0, err
	}
	reader := csv.NewReader(strings.NewReader(strings.TrimSpace(text)))
	reader.FieldsPerRecord = -1
	records, err := reader.ReadAll()
	if err != nil || len(records) == 0 {
		return 0, fmt.Errorf("Proxy 연결 수 조회 실패")
	}
	headers := map[string]int{}
	for i, name := range records[0] {
		headers[strings.TrimPrefix(name, "# ")] = i
	}
	column, ok := headers["scur"]
	if !ok {
		return 0, fmt.Errorf("Proxy 연결 수 근거 없음")
	}
	for _, row := range records[1:] {
		if len(row) > column && row[0] == "replicas" && row[1] == instanceID {
			return strconv.Atoi(row[column])
		}
	}
	return 0, fmt.Errorf("Proxy에서 Replica 경로를 확인하지 못했습니다")
}
