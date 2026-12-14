package recovery

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"reflect"
	"regexp"
	"syscall"
	"time"
)

var errArtifactBusy = errors.New("산출물 수집·정리 진행 중")

type Retirement struct {
	ArtifactID int64  `json:"artifactId"`
	HostID     string `json:"hostId"`
	File       string `json:"file"`
	Checksum   string `json:"checksum"`
}
type retirementRecord struct {
	Input    Retirement `json:"input"`
	Archives []string   `json:"archives"`
}

func (r Runner) artifactLock(id int64) (*os.File, error) {
	if id <= 0 {
		return nil, fmt.Errorf("산출물 식별 오류")
	}
	if err := os.MkdirAll(r.root(), 0700); err != nil {
		return nil, err
	}
	f, err := os.OpenFile(filepath.Join(r.root(), fmt.Sprintf("artifact-%d.lock", id)), os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err = syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, errArtifactBusy
	}
	return f, nil
}
func unlockArtifact(f *os.File) { syscall.Flock(int(f.Fd()), syscall.LOCK_UN); f.Close() }
func (r Runner) retirementPath(id int64) string {
	return filepath.Join(r.root(), fmt.Sprintf("retired-%d.json", id))
}
func plainFile(path string) error {
	info, err := os.Lstat(path)
	if err != nil {
		return err
	}
	if !info.Mode().IsRegular() {
		return fmt.Errorf("일반 파일만 정리 가능")
	}
	return nil
}

// 정리 의도를 먼저 영속화해 늦게 도착한 수집 요청의 파일 재생성을 막는다.
func (r Runner) Retire(ctx context.Context, input Retirement) (map[string]any, error) {
	if input.HostID == "" || input.HostID != r.HostID {
		return nil, fmt.Errorf("산출물 호스트 불일치")
	}
	lock, err := r.artifactLock(input.ArtifactID)
	for errors.Is(err, errArtifactBusy) {
		select {
		case <-ctx.Done():
			return nil, ctx.Err()
		case <-time.After(25 * time.Millisecond):
		}
		lock, err = r.artifactLock(input.ArtifactID)
	}
	if err != nil {
		return nil, err
	}
	defer unlockArtifact(lock)
	root, err := filepath.Abs(r.BackupDirectory)
	if err != nil {
		return nil, err
	}
	path, err := filepath.Abs(input.File)
	if err != nil || filepath.Dir(path) != root || !regexp.MustCompile(`^[a-f0-9]{64}$`).MatchString(input.Checksum) {
		return nil, fmt.Errorf("백업 소유 경로 불일치")
	}
	record := retirementRecord{Input: input, Archives: []string{}}
	tombstone := r.retirementPath(input.ArtifactID)
	encoded, err := os.ReadFile(tombstone)
	if err == nil {
		if json.Unmarshal(encoded, &record) != nil || !reflect.DeepEqual(record.Input, input) {
			return nil, fmt.Errorf("정리 원장 불일치")
		}
	} else if os.IsNotExist(err) {
		if err = plainFile(path); err != nil {
			return nil, err
		}
		if _, err = r.backupFile(Backup{File: path, Checksum: input.Checksum}); err != nil {
			return nil, err
		}
		entries, e := os.ReadDir(r.root())
		if e != nil {
			return nil, e
		}
		for _, entry := range entries {
			if !regexp.MustCompile(`^archive-[0-9]+$`).MatchString(entry.Name()) {
				continue
			}
			if !entry.IsDir() {
				return nil, fmt.Errorf("아카이브 디렉터리 형식 오류")
			}
			manifestPath := filepath.Join(r.root(), entry.Name(), "manifest.json")
			if e = plainFile(manifestPath); e != nil {
				return nil, e
			}
			raw, e := os.ReadFile(manifestPath)
			var m manifest
			if e != nil || json.Unmarshal(raw, &m) != nil {
				return nil, fmt.Errorf("아카이브 소유 근거 확인 실패")
			}
			if m.Backup.TaskID != input.ArtifactID {
				continue
			}
			if m.Backup.File != input.File || m.Backup.Checksum != input.Checksum || m.ID != entry.Name() {
				return nil, fmt.Errorf("아카이브 출처 불일치")
			}
			record.Archives = append(record.Archives, m.ID)
		}
		encoded, _ = json.Marshal(record)
		if err = writeSynced(tombstone, encoded); err != nil {
			return nil, err
		}
		if err = syncDirectory(r.root()); err != nil {
			return nil, err
		}
	} else {
		return nil, err
	}
	if err = ctx.Err(); err != nil {
		return nil, err
	}
	for _, id := range record.Archives {
		if !regexp.MustCompile(`^archive-[0-9]+$`).MatchString(id) {
			return nil, fmt.Errorf("정리 아카이브 식별 오류")
		}
		if err = os.RemoveAll(filepath.Join(r.root(), id)); err != nil {
			return nil, err
		}
	}
	for _, file := range []string{path, filepath.Join(r.root(), fmt.Sprintf("protection-%d.json", input.ArtifactID))} {
		if err = os.Remove(file); err != nil && !os.IsNotExist(err) {
			return nil, err
		}
	}
	if err = syncDirectory(root); err != nil {
		return nil, err
	}
	if err = syncDirectory(r.root()); err != nil {
		return nil, err
	}
	return r.retirementEvidence(record), nil
}
func (r Runner) retirementEvidence(record retirementRecord) map[string]any {
	return map[string]any{"state": "DELETED", "artifactId": record.Input.ArtifactID, "hostId": record.Input.HostID}
}

// 응답 유실 뒤 파일 부재만 대조한다. 일부가 남으면 자동으로 삭제를 이어 하지 않는다.
func (r Runner) InspectRetirement(input Retirement) (map[string]any, error) {
	if input.HostID != r.HostID {
		return nil, fmt.Errorf("정리 호스트 불일치")
	}
	lock, err := r.artifactLock(input.ArtifactID)
	if err != nil {
		return nil, err
	}
	defer unlockArtifact(lock)
	data, err := os.ReadFile(r.retirementPath(input.ArtifactID))
	var record retirementRecord
	if err != nil || json.Unmarshal(data, &record) != nil || !reflect.DeepEqual(record.Input, input) {
		return nil, fmt.Errorf("정리 의도 미확인")
	}
	paths := []string{input.File, filepath.Join(r.root(), fmt.Sprintf("protection-%d.json", input.ArtifactID))}
	for _, id := range record.Archives {
		paths = append(paths, filepath.Join(r.root(), id))
	}
	for _, path := range paths {
		if _, err = os.Lstat(path); !os.IsNotExist(err) {
			return nil, fmt.Errorf("정리 미완료 · 파일 확인 필요")
		}
	}
	return r.retirementEvidence(record), nil
}
