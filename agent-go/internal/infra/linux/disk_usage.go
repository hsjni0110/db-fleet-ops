package linux

import "syscall"

// DiskUsagePercent는 일반 사용자가 사용할 수 없는 파일시스템 공간의 비율을 백분율로 반환합니다.
func DiskUsagePercent(path string) (float64, error) {
	var stat syscall.Statfs_t

	if err := syscall.Statfs(path, &stat); err != nil {
		return 0.0, err
	}

	total := stat.Blocks * uint64(stat.Bsize)
	free := stat.Bavail * uint64(stat.Bsize)

	if total == 0 {
		return 0.0, nil
	}

	used := total - free

	return float64(used) /
		float64(total) *
		100.0, nil
}
