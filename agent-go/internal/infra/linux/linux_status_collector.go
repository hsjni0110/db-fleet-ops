package linux

import (
	"context"
	"os"
	"runtime"
	"strings"
	"time"
)

const cpuSampleInterval = 200 * time.Millisecond

// LinuxStatus는 CPU, 메모리, 루트 파일시스템의 사용률을 백분율로 담습니다.
type LinuxStatus struct {
	CPUUsagePercent    float64 `json:"cpuUsagePercent"`
	MemoryUsagePercent float64 `json:"memoryUsagePercent"`
	DiskUsagePercent   float64 `json:"diskUsagePercent"`
}

// LinuxStatusCollector는 Linux proc 파일과 파일시스템 통계에서 호스트 사용률을 수집합니다.
type LinuxStatusCollector struct {
}

// NewLinuxStatusCollector는 호스트를 측정하지 않고 수집기를 생성합니다.
func NewLinuxStatusCollector() *LinuxStatusCollector {
	return &LinuxStatusCollector{}
}

// Collect는 Linux 사용률을 측정하며, 수집 오류나 CPU 측정 중 발생한 취소를 반환합니다.
// Linux가 아닌 시스템에서는 모든 지표를 0으로 반환합니다.
func (c *LinuxStatusCollector) Collect(
	ctx context.Context,
) (LinuxStatus, error) {
	if runtime.GOOS != "linux" {
		return LinuxStatus{
			CPUUsagePercent:    0.0,
			MemoryUsagePercent: 0.0,
			DiskUsagePercent:   0.0,
		}, nil
	}

	cpuUsagePercent, err := collectCPUUsagePercent(ctx)

	if err != nil {
		return LinuxStatus{}, err
	}

	memoryUsagePercent, err := collectMemoryUsagePercent()

	if err != nil {
		return LinuxStatus{}, err
	}

	diskUsagePercent, err := DiskUsagePercent("/")

	if err != nil {
		return LinuxStatus{}, err
	}

	return LinuxStatus{
		CPUUsagePercent:    cpuUsagePercent,
		MemoryUsagePercent: memoryUsagePercent,
		DiskUsagePercent:   diskUsagePercent,
	}, nil
}

func collectCPUUsagePercent(
	ctx context.Context,
) (float64, error) {
	before, err := readCPUStat()

	if err != nil {
		return 0.0, err
	}

	select {
	case <-ctx.Done():
		return 0.0, ctx.Err()

	case <-time.After(cpuSampleInterval):
	}

	after, err := readCPUStat()

	if err != nil {
		return 0.0, err
	}

	return CalculateCPUUsagePercent(
		before,
		after,
	), nil
}

func readCPUStat() (CPUStat, error) {
	fileBytes, err := os.ReadFile("/proc/stat")

	if err != nil {
		return CPUStat{}, err
	}

	lines := strings.Split(string(fileBytes), "\n")

	return ParseCPUStat(lines[0])
}

func collectMemoryUsagePercent() (float64, error) {
	fileBytes, err := os.ReadFile("/proc/meminfo")

	if err != nil {
		return 0.0, err
	}

	info, err := ParseMemoryInfo(
		string(fileBytes),
	)

	if err != nil {
		return 0.0, err
	}

	return info.UsagePercent(), nil
}
