// recovery 패키지는 특정 스키마를 전제로 하지 않고 검증된 MySQL 백업을 복원합니다.
package recovery

import (
	"context"
	"db-fleetops-agent/internal/port"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"time"
)

const operationTimeout = 10 * time.Minute

// Execute는 카탈로그나 계획을 수집하거나, 저장된 근거를 검증한 뒤 복원, 재생, 검증을 수행합니다.
// 하위 프로세스와 DB 작업에는 10분의 컨텍스트 제한 시간을 적용하며, 로컬 파일 읽기와 계획 계산은 동기식으로 수행합니다.
// 근거가 더 이상 유효하지 않으면 무효화된 JSON 결과를 반환합니다.
// 실행 실패는 오류로 반환하며, 생성된 복구 후보는 호출이 끝난 뒤에도 유지됩니다.
func (r Runner) Execute(ctx context.Context, req Request) (map[string]any, error) {
	ctx, cancel := context.WithTimeout(ctx, operationTimeout)
	defer cancel()
	if req.Action == "catalog" || req.Action == "plan" {
		var m manifest
		var err error
		if req.ArchiveID != "" {
			m, err = r.storedArchive(req, req.ArchiveID)
		} else {
			m, err = r.capture(ctx, req)
		}
		if err != nil {
			return nil, err
		}
		if req.Action == "catalog" {
			if req.ArchiveID == "" {
				defer os.RemoveAll(filepath.Join(r.root(), m.ID))
			}
			if _, err = r.decode(ctx, m); err != nil {
				return nil, err
			}
			return catalog(m), nil
		}
		return r.makePlan(ctx, req, m)
	}
	name, err := candidate(req.CandidateID)
	if err != nil {
		return nil, err
	}
	m, err := r.artifacts(ctx, req)
	if err != nil {
		return map[string]any{"error": err.Error(), "invalidated": true}, nil
	}
	switch req.Action {
	case "restore":
		err = r.restore(ctx, name, req)
	case "replay":
		err = r.replay(ctx, name, req, m)
	case "verify":
		return verify(ctx, name, req)
	default:
		return nil, fmt.Errorf("미지원 복구 Task")
	}
	if err != nil {
		var resourceErr *resourceFailure
		if errors.As(err, &resourceErr) {
			return resourceErr.result(), nil
		}
		return nil, err
	}
	result := map[string]any{"candidateId": req.CandidateID}
	if req.Action == "restore" && r.Runtime != nil {
		resource, err := r.Runtime.Inspect(ctx, port.InstanceRef{HostID: r.HostID, InstanceID: req.CandidateID, RuntimeID: name})
		if err != nil {
			return (&resourceFailure{cause: err, hostID: r.HostID, instanceID: req.CandidateID, resource: port.RuntimeInstance{RuntimeID: name, VolumeID: req.CandidateID}}).result(), nil
		}
		uuid, err := mysql(ctx, name, req.Schema, "SELECT @@server_uuid", nil)
		if err != nil {
			return (&resourceFailure{cause: err, hostID: r.HostID, instanceID: req.CandidateID, resource: resource}).result(), nil
		}
		result["resource"] = map[string]any{"hostId": r.HostID, "instanceId": req.CandidateID, "volumeId": resource.VolumeID, "runtimeId": resource.RuntimeID, "serverUuid": strings.TrimSpace(string(uuid)), "state": resource.State}
	}
	return result, nil
}
