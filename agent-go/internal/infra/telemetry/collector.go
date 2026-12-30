package telemetry

import (
	"context"
	"database/sql"
	"db-fleetops-agent/internal/infra/linux"
	"db-fleetops-agent/internal/port"
	"encoding/json"
	"fmt"
	driver "github.com/go-sql-driver/mysql"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

type sample struct {
	at          time.Time
	runtime     string
	cpu         uint64
	read, write uint64
	disk        bool
	selects     uint64
	uptime      uint64
	userSelects uint64
	hostCPU     linux.CPUStat
	hostValid   bool
	cpuCores    float64
	mysql       bool
}

// Collector는 Docker 누적값의 차이를 계산한다. 최초 관측·재시작·수집 단절은 속도 0으로 표시하지 않는다.
type Collector struct {
	client   *http.Client
	hostID   string
	mu       sync.Mutex
	previous map[string]sample
}

func New(hostID string) *Collector {
	return &Collector{hostID: hostID, previous: map[string]sample{}, client: &http.Client{Transport: &http.Transport{DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "unix", "/var/run/docker.sock")
	}}, Timeout: 2 * time.Second}}
}
func (c *Collector) docker(ctx context.Context, path string, value any) error {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "http://docker"+path, nil)
	if err != nil {
		return err
	}
	response, err := c.client.Do(req)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("Docker stats HTTP %d", response.StatusCode)
	}
	return json.NewDecoder(io.LimitReader(response.Body, 2<<20)).Decode(value)
}
func (c *Collector) Probe(ctx context.Context, t port.TelemetryTarget) port.NodeTelemetry {
	result := port.NodeTelemetry{InstanceID: t.InstanceID, RuntimeID: t.RuntimeID, ServerUUID: t.ServerUUID, ObservedAt: time.Now().UTC()}
	current := sample{at: result.ObservedAt, runtime: t.RuntimeID}
	var inspected struct {
		ID    string
		State struct {
			Running   bool
			StartedAt string
		}
		Config     struct{ Labels map[string]string }
		HostConfig struct {
			NanoCpus  int64
			CpuQuota  int64
			CpuPeriod int64
		}
	}
	err := c.docker(ctx, "/containers/"+url.PathEscape(t.RuntimeID)+"/json", &inspected)
	if err != nil {
		result.Error = err.Error()
		return result
	}
	if t.HostID != c.hostID || inspected.Config.Labels["db-fleetops.host-id"] != c.hostID || inspected.Config.Labels["db-fleetops.instance-id"] != t.InstanceID {
		result.Error = "Docker 소유권 불일치"
		return result
	}
	if !inspected.State.Running {
		result.Error = "Container is not running"
		return result
	}
	current.cpuCores = float64(runtime.NumCPU())
	if inspected.HostConfig.NanoCpus > 0 {
		current.cpuCores = float64(inspected.HostConfig.NanoCpus) / 1e9
	} else if inspected.HostConfig.CpuQuota > 0 && inspected.HostConfig.CpuPeriod > 0 {
		current.cpuCores = float64(inspected.HostConfig.CpuQuota) / float64(inspected.HostConfig.CpuPeriod)
	}
	readHost(&current, &result)
	current.runtime = inspected.ID + ":" + inspected.State.StartedAt
	var stats struct {
		CPU struct {
			Usage struct {
				Total uint64 `json:"total_usage"`
			} `json:"cpu_usage"`
		} `json:"cpu_stats"`
		Memory struct {
			Usage, Limit uint64
			Stats        map[string]uint64
		} `json:"memory_stats"`
		Block struct {
			Entries []struct {
				Op    string
				Value uint64
			} `json:"io_service_bytes_recursive"`
		} `json:"blkio_stats"`
	}
	err = c.docker(ctx, "/containers/"+url.PathEscape(inspected.ID)+"/stats?stream=false&one-shot=true", &stats)
	if err == nil {
		current.cpu = stats.CPU.Usage.Total
		current.disk = stats.Block.Entries != nil
		for _, entry := range stats.Block.Entries {
			switch strings.ToLower(entry.Op) {
			case "read":
				current.read += entry.Value
			case "write":
				current.write += entry.Value
			}
		}
		cache := stats.Memory.Stats["inactive_file"]
		if cache == 0 {
			cache = stats.Memory.Stats["total_inactive_file"]
		}
		usage := stats.Memory.Usage
		if cache < usage {
			usage -= cache
		}
		result.MemoryBytes = number(float64(usage))
		result.MemoryLimitBytes = number(float64(stats.Memory.Limit))
	} else {
		result.Error = err.Error()
	}
	mysqlErr := readMySQL(ctx, t, &current, &result)
	if mysqlErr != nil {
		result.Error = strings.TrimSpace(result.Error + " " + mysqlErr.Error())
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	previous, exists := c.previous[t.InstanceID]
	if exists {
		applyRates(&result, current, previous, err == nil)
	}
	c.previous[t.InstanceID] = current
	// 제거된 노드의 관측은 한 분 뒤 폐기한다.
	for id, old := range c.previous {
		if current.at.Sub(old.at) > time.Minute {
			delete(c.previous, id)
		}
	}
	return result
}
func applyRates(result *port.NodeTelemetry, current, previous sample, dockerAvailable bool) {
	if current.runtime == previous.runtime {
		seconds := current.at.Sub(previous.at).Seconds()
		if seconds > 0 && seconds <= 20 {
			if current.hostValid && previous.hostValid && current.hostCPU.TotalTime() > previous.hostCPU.TotalTime() && current.hostCPU.IdleTime() >= previous.hostCPU.IdleTime() {
				result.HostCPUPercent = number(linux.CalculateCPUUsagePercent(previous.hostCPU, current.hostCPU))
			}
			if dockerAvailable && previous.cpu > 0 {
				result.CPUPercent = rate(current.cpu, previous.cpu, seconds*1e7)
				if result.CPUPercent != nil && current.cpuCores > 0 {
					result.CPUCapacityPercent = number(*result.CPUPercent / current.cpuCores)
				}
			}
			if dockerAvailable && current.disk && previous.disk {
				result.DiskReadBytesPerSecond = rate(current.read, previous.read, seconds)
				result.DiskWriteBytesPerSecond = rate(current.write, previous.write, seconds)
			}
			if current.mysql && previous.mysql && current.uptime >= previous.uptime {
				result.SelectPerSecond = rate(current.selects, previous.selects, seconds)
				result.UserSelectPerSecond = rate(current.userSelects, previous.userSelects, seconds)
			}
		}
	}
}
func number(v float64) *float64 { return &v }
func rate(current, previous uint64, seconds float64) *float64 {
	if current < previous || seconds <= 0 {
		return nil
	}
	return number(float64(current-previous) / seconds)
}
func readMySQL(ctx context.Context, t port.TelemetryTarget, s *sample, result *port.NodeTelemetry) error {
	config := driver.NewConfig()
	config.User = t.Username
	config.Passwd = t.Password
	config.Net = "tcp"
	config.Addr = "fleetops-db-" + t.InstanceID + ":3306"
	config.Timeout = time.Second
	config.ReadTimeout = time.Second
	db, err := sql.Open("mysql", config.FormatDSN())
	if err != nil {
		return err
	}
	defer db.Close()
	db.SetMaxOpenConns(1)
	var uuid string
	if err = db.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&uuid); err != nil {
		return err
	}
	if uuid != t.ServerUUID {
		return fmt.Errorf("MySQL server_uuid mismatch")
	}
	rows, err := db.QueryContext(ctx, "SHOW GLOBAL STATUS WHERE Variable_name IN ('Com_select','Threads_connected','Uptime')")
	if err != nil {
		return err
	}
	defer rows.Close()
	values := map[string]uint64{}
	for rows.Next() {
		var name, value string
		if err = rows.Scan(&name, &value); err != nil {
			return err
		}
		parsed, parseErr := strconv.ParseUint(value, 10, 64)
		if parseErr != nil {
			return parseErr
		}
		values[name] = parsed
	}
	if err = rows.Err(); err != nil {
		return err
	}
	if err = rows.Close(); err != nil {
		return err
	}
	if len(values) != 3 {
		return fmt.Errorf("MySQL status counters missing")
	}
	// 관측 계정과 MySQL 내부 계정의 SELECT는 사용자 읽기 활동에서 제외한다.
	err = db.QueryRowContext(ctx, `SELECT COALESCE(SUM(COUNT_STAR),0)
        FROM performance_schema.events_statements_summary_by_user_by_event_name
        WHERE EVENT_NAME='statement/sql/select' AND USER IS NOT NULL
        AND USER <> ? AND USER NOT IN ('mysql.sys','mysql.session','mysql.infoschema')`, t.Username).Scan(&s.userSelects)
	if err != nil {
		return err
	}
	var active, waits float64
	err = db.QueryRowContext(ctx, `SELECT COUNT(*), COALESCE(SUM(LOWER(COALESCE(STATE,'')) LIKE '%lock%'),0)
        FROM information_schema.PROCESSLIST WHERE COMMAND='Query'
        AND ID <> CONNECTION_ID() AND USER <> ? AND USER <> 'system user'`, t.Username).Scan(&active, &waits)
	if err != nil {
		return err
	}
	result.ActiveQueries = number(active)
	result.LockWaits = number(waits)
	s.selects = values["Com_select"]
	s.uptime = values["Uptime"]
	s.mysql = true
	result.Connections = number(float64(values["Threads_connected"]))
	return nil
}

// Docker 호스트 Linux 커널의 여유 자원을 읽는다. Docker Desktop에서는 VM 기준이다.
func readHost(s *sample, result *port.NodeTelemetry) {
	cpu, err := os.ReadFile("/proc/stat")
	if err != nil {
		return
	}
	parsed, err := linux.ParseCPUStat(strings.SplitN(string(cpu), "\n", 2)[0])
	if err != nil {
		return
	}
	memory, err := os.ReadFile("/proc/meminfo")
	if err != nil {
		return
	}
	info, err := linux.ParseMemoryInfo(string(memory))
	if err != nil || info.MemAvailableKB == 0 || info.MemAvailableKB > info.MemTotalKB {
		return
	}
	s.hostCPU = parsed
	s.hostValid = true
	result.HostMemoryAvailableBytes = number(float64(info.MemAvailableKB) * 1024)
}
