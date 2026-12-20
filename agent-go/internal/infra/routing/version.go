package routing

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// 활성 Agent 하나의 로컬 원장이다. 재시작 후 이전 토폴로지 명령이 새 경로를 덮어쓰지 못하게 한다.
func (h *HAProxy) loadVersion(cluster string) error {
	if h.StateDirectory == "" {
		return nil
	}
	raw, err := os.ReadFile(filepath.Join(h.StateDirectory, cluster+".version"))
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return fmt.Errorf("라우팅 버전 원장 조회 실패")
	}
	version, err := strconv.ParseInt(strings.TrimSpace(string(raw)), 10, 64)
	if err != nil || version < 1 {
		return fmt.Errorf("라우팅 버전 원장 손상 · 변경 중단")
	}
	if version > h.versions[cluster] {
		h.versions[cluster] = version
	}
	return nil
}

func (h *HAProxy) saveVersion(cluster string, version int64) error {
	if h.StateDirectory == "" {
		return nil
	}
	if err := os.MkdirAll(h.StateDirectory, 0700); err != nil {
		return err
	}
	file, err := os.CreateTemp(h.StateDirectory, ".version-")
	if err != nil {
		return err
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if _, err = file.WriteString(strconv.FormatInt(version, 10)); err != nil {
		return err
	}
	if err = file.Sync(); err != nil {
		return err
	}
	if err = file.Close(); err != nil {
		return err
	}
	if err = os.Rename(file.Name(), filepath.Join(h.StateDirectory, cluster+".version")); err != nil {
		return err
	}
	dir, err := os.Open(h.StateDirectory)
	if err != nil {
		return err
	}
	defer dir.Close()
	return dir.Sync()
}
