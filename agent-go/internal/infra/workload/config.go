package workload

import (
	"encoding/json"
	"fmt"
	"io"
)

// WriteConfig는 stdin 요청만 받아 고정 tmpfs 경로에 0600으로 저장한다.
func WriteConfig(path string, r io.Reader) error {
	if path != "/workload/request.json" {
		return fmt.Errorf("invalid config path")
	}
	b, err := io.ReadAll(io.LimitReader(r, (2<<20)+1))
	if err != nil || len(b) > 2<<20 {
		return fmt.Errorf("invalid config size")
	}
	var c Command
	if json.Unmarshal(b, &c) != nil {
		return fmt.Errorf("invalid config payload")
	}
	return atomicJSON(path, c)
}
