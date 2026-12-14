package recovery

import (
	"context"
	"db-fleetops-agent/internal/port"
	"fmt"
	"strconv"
	"strings"
	"time"
)

type DumpVerification struct {
	Tables      map[string]int64
	RuleResults []map[string]any
	Resource    map[string]any
}

// 원본 스키마에 임시 테이블을 만들지 않고 별도 네트워크 격리 인스턴스에서 검사한다.
func (r Runner) VerifyDump(ctx context.Context, req Request) (result DumpVerification, failure error) {
	result = DumpVerification{Tables: map[string]int64{}, RuleResults: []map[string]any{}}
	remover, ok := r.Runtime.(port.VolumeRemover)
	if !ok {
		return result, fmt.Errorf("검증 자원 정리 기능 필요")
	}
	if req.Backup.ServerVersion == "" {
		return result, fmt.Errorf("검증 백업 버전 필수")
	}
	name, err := candidate(req.CandidateID)
	if err != nil {
		return result, err
	}
	result.Resource = map[string]any{"hostId": r.HostID, "instanceId": req.CandidateID, "volumeId": req.CandidateID, "runtimeId": name, "state": "REQUIRES_INSPECTION"}
	if err = r.restore(ctx, name, req); err != nil {
		return result, err
	}
	names, err := mysql(ctx, name, req.Schema, "SHOW FULL TABLES WHERE Table_type='BASE TABLE'", nil)
	if err != nil {
		return result, err
	}
	for _, line := range strings.Split(strings.TrimSpace(string(names)), "\n") {
		if line == "" {
			continue
		}
		table := strings.Split(line, "\t")[0]
		check, err := verifyTable(ctx, name, req.Schema, table, map[string]string{})
		if err != nil {
			return result, err
		}
		count, err := strconv.ParseInt(check["actual"].(string), 10, 64)
		if err != nil {
			return result, err
		}
		result.Tables[table] = count
	}
	for required := range req.Backup.Tables {
		if _, ok := result.Tables[required]; !ok {
			return result, fmt.Errorf("필수 백업 테이블 누락")
		}
	}
	if len(result.Tables) == 0 {
		return result, fmt.Errorf("검증할 업무 테이블 없음")
	}
	if _, err = mysql(ctx, name, req.Schema, "CREATE USER 'fleetops_recovery_check'@'localhost'; GRANT SELECT ON "+quote(strings.ReplaceAll(req.Schema, "_", `\_`))+".* TO 'fleetops_recovery_check'@'localhost'; SET GLOBAL super_read_only=ON", nil); err != nil {
		return result, err
	}
	for _, rule := range req.Backup.Rules {
		started := time.Now()
		value, err := verifyRule(ctx, name, req.Schema, rule)
		if err != nil {
			return result, err
		}
		count, err := strconv.ParseInt(value, 10, 64)
		if err != nil {
			return result, err
		}
		status := "VERIFIED"
		if count != 0 {
			status = "FAILED"
		}
		result.RuleResults = append(result.RuleResults, map[string]any{"code": rule.Code, "name": rule.Name, "status": status, "violationCount": count, "durationMillis": time.Since(started).Milliseconds(), "message": "격리 복구본 업무 규칙 검사"})
	}
	ref := port.InstanceRef{HostID: r.HostID, InstanceID: req.CandidateID, RuntimeID: name, VolumeID: req.CandidateID, CommandID: req.CandidateID}
	if err = r.Runtime.Stop(ctx, ref); err != nil {
		return result, err
	}
	if err = r.Runtime.Remove(ctx, ref); err != nil {
		return result, err
	}
	if err = remover.RemoveVolume(ctx, ref); err != nil {
		return result, err
	}
	result.Resource["state"] = "REMOVED"
	return result, nil
}
