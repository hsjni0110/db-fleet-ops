package linux

import (
	"fmt"
	"strconv"
	"strings"
)

// MemoryInfo는 /proc/meminfo의 전체 메모리와 사용 가능한 메모리를 킬로바이트 단위로 담습니다.
type MemoryInfo struct {
	MemTotalKB     uint64
	MemAvailableKB uint64
}

// ParseMemoryInfo는 전체 및 사용 가능한 메모리를 읽으며, 잘못된 줄은 건너뛰고 0이 아닌 전체 메모리 값을 요구합니다.
func ParseMemoryInfo(content string) (MemoryInfo, error) {
	var info MemoryInfo

	lines := strings.Split(content, "\n")

	for _, line := range lines {
		fields := strings.Fields(line)

		if len(fields) < 2 {
			continue
		}

		key := strings.TrimSuffix(fields[0], ":")

		value, err := strconv.ParseUint(fields[1], 10, 64)

		if err != nil {
			continue
		}

		switch key {
		case "MemTotal":
			info.MemTotalKB = value
		case "MemAvailable":
			info.MemAvailableKB = value
		}
	}

	if info.MemTotalKB == 0 {
		return MemoryInfo{}, fmt.Errorf("MemTotal not found")
	}

	return info, nil
}

// UsagePercent는 전체 메모리에서 사용 가능한 메모리를 빼 사용률을 계산하며, 전체 메모리가 0이면 0을 반환합니다.
func (m MemoryInfo) UsagePercent() float64 {
	if m.MemTotalKB == 0 {
		return 0.0
	}

	used := m.MemTotalKB - m.MemAvailableKB

	return float64(used) /
		float64(m.MemTotalKB) *
		100.0
}
