package linux

import (
	"fmt"
	"strconv"
	"strings"
)

// CPUStat는 /proc/stat의 전체 CPU 행에서 읽은 누적 CPU 시간 카운터를 담습니다.
type CPUStat struct {
	User    uint64
	Nice    uint64
	System  uint64
	Idle    uint64
	IOWait  uint64
	IRQ     uint64
	SoftIRQ uint64
	Steal   uint64
}

// ParseCPUStat는 전체 CPU 행을 해석하며, steal 시간까지 여덟 개의 카운터를 요구합니다.
// 카운터가 누락되거나 전체 CPU 행이 아니거나 숫자 형식이 잘못되면 오류를 반환합니다.
func ParseCPUStat(line string) (CPUStat, error) {
	fields := strings.Fields(line)

	const requiredCPUFields = 9 // cpu 표시와 그 뒤의 시간 카운터 여덟 개를 포함합니다.
	if len(fields) < requiredCPUFields || fields[0] != "cpu" {
		return CPUStat{}, fmt.Errorf("invalid cpu stat line")
	}

	values := make([]uint64, 0, len(fields)-1)

	for _, field := range fields[1:] {
		value, err := strconv.ParseUint(field, 10, 64)

		if err != nil {
			return CPUStat{}, err
		}

		values = append(values, value)
	}

	return CPUStat{
		User:    values[0],
		Nice:    values[1],
		System:  values[2],
		Idle:    values[3],
		IOWait:  values[4],
		IRQ:     values[5],
		SoftIRQ: values[6],
		Steal:   values[7],
	}, nil
}

// IdleTime은 유휴 시간과 입출력 대기 시간 카운터의 합을 반환합니다.
func (s CPUStat) IdleTime() uint64 {
	return s.Idle + s.IOWait
}

// TotalTime은 기록된 CPU 시간 카운터의 합을 반환합니다.
func (s CPUStat) TotalTime() uint64 {
	return s.User +
		s.Nice +
		s.System +
		s.Idle +
		s.IOWait +
		s.IRQ +
		s.SoftIRQ +
		s.Steal
}

// CalculateCPUUsagePercent는 두 측정값 사이의 CPU 사용률을 계산하며, 전체 시간이 같으면 0을 반환합니다.
func CalculateCPUUsagePercent(
	before CPUStat,
	after CPUStat,
) float64 {
	totalDelta := after.TotalTime() - before.TotalTime()
	idleDelta := after.IdleTime() - before.IdleTime()

	if totalDelta == 0 {
		return 0.0
	}

	return float64(totalDelta-idleDelta) /
		float64(totalDelta) *
		100.0
}
