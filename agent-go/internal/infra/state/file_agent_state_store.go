package state

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"

	"db-fleetops-agent/internal/domain"
)

// FileAgentStateStore는 등록 인증 정보를 로컬 JSON 파일로 저장합니다.
type FileAgentStateStore struct {
	filePath string
}

// NewFileAgentStateStore는 파일을 읽거나 생성하지 않고 지정한 경로에 상태 저장소를 연결합니다.
func NewFileAgentStateStore(
	filePath string,
) *FileAgentStateStore {
	return &FileAgentStateStore{
		filePath: filePath,
	}
}

// Load는 등록 상태를 읽으며, 파일이 없으면 오류 없이 빈 상태를 반환합니다.
func (s *FileAgentStateStore) Load(
	ctx context.Context,
) (domain.AgentState, error) {
	_, err := os.Stat(s.filePath)

	if errors.Is(err, os.ErrNotExist) {
		return domain.AgentState{}, nil
	}

	if err != nil {
		return domain.AgentState{}, err
	}

	fileBytes, err := os.ReadFile(s.filePath)

	if err != nil {
		return domain.AgentState{}, err
	}

	var state domain.AgentState

	if err := json.Unmarshal(fileBytes, &state); err != nil {
		return domain.AgentState{}, err
	}

	return state, nil
}

// Save는 등록 상태를 저장하며, 디렉터리가 없으면 소유자만 접근할 수 있는 권한으로 생성합니다.
// 기존 상태를 덮어쓰며, 파일시스템 오류를 반환합니다.
func (s *FileAgentStateStore) Save(
	ctx context.Context,
	state domain.AgentState,
) error {
	directory := filepath.Dir(s.filePath)

	if err := os.MkdirAll(
		directory,
		0700,
	); err != nil {
		return err
	}

	fileBytes, err := json.MarshalIndent(
		state,
		"",
		"  ",
	)

	if err != nil {
		return err
	}

	return os.WriteFile(
		s.filePath,
		fileBytes,
		0600,
	)
}
