package replication

import (
	"context"
	"crypto/sha256"
	agentmysql "db-fleetops-agent/internal/infra/mysql"
	"db-fleetops-agent/internal/infra/recovery"
	"db-fleetops-agent/internal/infra/routing"
	"db-fleetops-agent/internal/port"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

type TransitionHandler struct {
	Runtime           port.InstanceRuntime
	Router            *routing.HAProxy
	HostID, Directory string
	Authorize         func(context.Context, port.Task) error
}

type recoveryApproval struct {
	recovery.Request
	ApprovedFingerprint string    `json:"approvedFingerprint"`
	ApprovalExpiresAt   time.Time `json:"approvalExpiresAt"`
}

type transitionCandidate struct {
	Reference  port.InstanceRef `json:"reference"`
	ServerUUID string           `json:"serverUuid"`
}

type transitionRequest struct {
	Strategy         string                `json:"strategy"`
	DataLossAccepted bool                  `json:"dataLossAccepted"`
	Candidates       []transitionCandidate `json:"candidates"`
	Recovery         *recoveryApproval     `json:"recovery"`
	TransitionID     string                `json:"transitionId"`
	Intent           string                `json:"intent"`
	ClusterID        string                `json:"clusterId"`
	TopologyVersion  int64                 `json:"topologyVersion"`
	SourceUUID       string                `json:"sourceUuid"`
	TargetUUID       string                `json:"targetUuid"`
	Source           port.InstanceRef      `json:"source"`
	Target           port.InstanceRef      `json:"target"`
	ProxyRuntimeID   string                `json:"proxyRuntimeId"`
	DatabaseName     string                `json:"databaseName"`
	Username         string                `json:"username"`
	Password         string                `json:"password"`
	ServiceGrants    []string              `json:"serviceGrants"`
	ServiceUsername  string                `json:"serviceUsername"`
	ReadUsername     string                `json:"readUsername"`
	ServicePassword  string                `json:"servicePassword"`
}

type TransitionResult struct {
	StageDetails         map[string]string    `json:"stageDetails,omitempty"`
	Strategy             string               `json:"strategy"`
	DataLossPossible     bool                 `json:"dataLossPossible"`
	CandidateSetVerified bool                 `json:"candidateSetVerified"`
	RelayLogApplied      bool                 `json:"relayLogApplied"`
	TargetRuntimeID      string               `json:"targetRuntimeId"`
	SourceRuntimeID      string               `json:"sourceRuntimeId"`
	PitrVerified         bool                 `json:"pitrVerified"`
	TransitionID         string               `json:"transitionId"`
	SourceUUID           string               `json:"sourceUuid"`
	TargetUUID           string               `json:"targetUuid"`
	Verified             bool                 `json:"verified"`
	MutationStarted      bool                 `json:"mutationStarted"`
	Fenced               bool                 `json:"fenced"`
	FinalGTID            string               `json:"finalGtid"`
	WholeSeedVerified    bool                 `json:"wholeSeedVerified"`
	FinalGTIDIncluded    bool                 `json:"finalGtidIncluded"`
	ErrantFree           bool                 `json:"errantFree"`
	ServiceRestored      bool                 `json:"serviceRestored"`
	Reason               string               `json:"reason"`
	Stages               map[string]time.Time `json:"stages"`
}

func (h *TransitionHandler) Supports(kind string) bool { return kind == "MYSQL_TRANSITION" }

func (h *TransitionHandler) Handle(ctx context.Context, task port.Task) (string, error) {
	var request transitionRequest
	if json.Unmarshal([]byte(task.ParametersJSON), &request) != nil {
		return "", port.ErrNoSideEffect
	}
	result := TransitionResult{TransitionID: request.TransitionID, SourceUUID: request.SourceUUID, TargetUUID: request.TargetUUID, Stages: map[string]time.Time{}}
	err := h.transition(ctx, task, request, &result)
	if err != nil {
		result.Reason = err.Error()
		// 변경을 시작하지 않았다면 종료를 확정할 수 있다. 변경 후 실패는 별도 점검이 필요하다.
		result.Verified = !result.MutationStarted
	}
	payload, encodeErr := json.Marshal(result)
	return string(payload), encodeErr
}

func (h *TransitionHandler) transition(ctx context.Context, task port.Task, r transitionRequest, result *TransitionResult) error {
	strategy, err := transitionStrategy(r)
	if err != nil {
		return err
	}
	r.Strategy = strategy
	result.Strategy = strategy
	if h.Runtime == nil || h.Router == nil || h.Authorize == nil || h.Directory == "" || h.HostID == "" || r.Source.HostID != h.HostID || r.Target.HostID != h.HostID ||
		!serverUUIDPattern.MatchString(r.TransitionID) || !serverUUIDPattern.MatchString(r.ClusterID) || r.Source.InstanceID == r.Target.InstanceID ||
		!schemaNamePattern.MatchString(r.DatabaseName) || !schemaNamePattern.MatchString(r.ServiceUsername) || r.ServicePassword == "" ||
		(r.Intent != "HA_FAILOVER" && r.Intent != "PLANNED_SWITCHOVER" && r.Intent != "PITR_CUTOVER") {
		return fmt.Errorf("전환 소유권·의도·접속 입력 검증 실패")
	}
	sourceStopped := false
	for index, ref := range []port.InstanceRef{r.Source, r.Target} {
		actual, err := h.Runtime.Inspect(ctx, ref)
		stopped := index == 0 && actual.State == "exited" && strategy == "BEST_EFFORT" && r.Intent == "HA_FAILOVER" && r.DataLossAccepted
		if err != nil || (actual.State != "running" && !stopped) || (stopped && (actual.RuntimeID != ref.RuntimeID || ref.CommandID == "" || ref.VolumeID == "")) {
			return fmt.Errorf("원본 또는 후보 실행 상태 미확인")
		}
		if index == 0 {
			sourceStopped = stopped
			r.Source.RuntimeID = actual.RuntimeID
			result.SourceRuntimeID = actual.RuntimeID
		} else {
			r.Target.RuntimeID = actual.RuntimeID
			result.TargetRuntimeID = actual.RuntimeID
		}
	}
	if r.Intent == "PITR_CUTOVER" {
		return h.pitrCutover(ctx, task, r, result)
	}
	var manifest SeedManifest
	raw, err := os.ReadFile(filepath.Join(h.Directory, "replica-"+r.Target.InstanceID, "manifest.json"))
	if err != nil || json.Unmarshal(raw, &manifest) != nil || manifest.Validate(r.SourceUUID, manifest.Schemas) != nil ||
		manifest.SourceInstanceID != r.Source.InstanceID || !sha256Pattern.MatchString(manifest.SchemaFingerprint) {
		return fmt.Errorf("전체 seed와 스키마 출처 근거 없음 · 재구축 필요")
	}
	if sourceStopped {
		return h.stoppedSourceFailover(ctx, task, r, manifest, result)
	}
	sourceState, err := transitionState(ctx, r.Source.RuntimeID)
	if err != nil || sourceState.UUID != r.SourceUUID || sourceState.ReadOnly || sourceState.SuperReadOnly {
		return fmt.Errorf("원본 신원·쓰기 상태 확인 실패")
	}
	target, err := openDatabase("fleetops-db-"+r.Target.InstanceID, r.Username, r.Password)
	if err != nil {
		return fmt.Errorf("후보 관리 접속 실패")
	}
	defer target.Close()
	var candidate Observation
	if err = probeTarget(ctx, target, &candidate); err != nil || candidate.ServerUUID != r.TargetUUID || candidate.SourceUUID != r.SourceUUID ||
		!candidate.ReadOnly || !candidate.SuperReadOnly || !candidate.ApplierRunning || !candidate.AutoPosition || candidate.Filtered || candidate.ApplierError != 0 {
		return fmt.Errorf("후보 복제 출처·읽기 전용·적용 상태 부적격")
	}
	if err = validateSourceObjects(ctx, r.Source.RuntimeID); err != nil {
		return err
	}
	if err = validateServiceAccounts(ctx, r, manifest.Schemas...); err != nil {
		return err
	}
	result.Stages["WRITE_DRAIN_STARTED"] = time.Now().UTC()
	if err = waitForWriteTransactions(ctx, r.Source.RuntimeID); err != nil {
		result.Reason = err.Error()
		if recordErr := h.record(result, "WRITE_DRAIN_ABORTED"); recordErr != nil {
			return recordErr
		}
		return err
	}
	if err = h.Authorize(ctx, task); err != nil {
		return fmt.Errorf("변경 직전 전환 권한 취소 또는 관측 만료")
	}
	return h.withWritePauseBudget(ctx, result, func(ctx context.Context) error {
		// 서버 측 잠금 제한도 둔다. 응답이 사라지면 실제 상태를 읽어 성공 여부를 확인한다.
		mutation, cancel := context.WithTimeout(ctx, 3*time.Second)
		err = rootSQL(mutation, r.Source.RuntimeID, strings.NewReader("SET SESSION lock_wait_timeout=1; SET PERSIST super_read_only=ON;"))
		cancel()
		sourceState, inspectErr := transitionState(ctx, r.Source.RuntimeID)
		if inspectErr != nil || sourceState.UUID != r.SourceUUID || !sourceState.SuperReadOnly || !sourceState.ReadOnly {
			return fmt.Errorf("원본 쓰기 차단 미확인 · 승격 중단")
		}
		result.FinalGTID = sourceState.GTID
		if result.FinalGTID == "" {
			return fmt.Errorf("최종 GTID 미확인")
		}
		sourceSchema, err := schemaFingerprint(ctx, r.Source.RuntimeID)
		if err != nil || sourceSchema != manifest.SchemaFingerprint {
			return fmt.Errorf("seed 이후 서비스 스키마 변경 · 승격 중단")
		}
		var waited int
		catchup, stop := context.WithTimeout(ctx, 12*time.Second)
		err = target.QueryRowContext(catchup, "SELECT WAIT_FOR_EXECUTED_GTID_SET(?,10)", result.FinalGTID).Scan(&waited)
		stop()
		if err != nil || waited != 0 {
			return fmt.Errorf("최종 GTID 적용 시간 초과 · 승격 중단")
		}
		var missing, errant string
		if err = target.QueryRowContext(ctx, "SELECT GTID_SUBTRACT(?,@@GLOBAL.gtid_executed),GTID_SUBTRACT(@@GLOBAL.gtid_executed,?)", result.FinalGTID, result.FinalGTID).Scan(&missing, &errant); err != nil || missing != "" || errant != "" {
			return fmt.Errorf("최종 GTID 누락 또는 독립 트랜잭션 발견")
		}
		targetSchema, err := schemaFingerprint(ctx, r.Target.RuntimeID)
		if err != nil || targetSchema != sourceSchema {
			return fmt.Errorf("후보 서비스 스키마 불일치")
		}
		sourceRows, err := dataFingerprint(ctx, r.Source.RuntimeID, manifest.Schemas)
		if err != nil {
			return err
		}
		targetRows, err := dataFingerprint(ctx, r.Target.RuntimeID, manifest.Schemas)
		if err != nil || sourceRows != targetRows {
			return fmt.Errorf("최종 기준점 업무 데이터 불일치")
		}
		result.WholeSeedVerified, result.FinalGTIDIncluded, result.ErrantFree = true, true, true
		if err = h.record(result, "FINAL_GTID_VERIFIED", fmt.Sprintf("finalGtid=%s\nmissing=%s errant=%s", result.FinalGTID, missing, errant)); err != nil {
			return err
		}
		if err = h.fence(ctx, r.Source); err != nil {
			return err
		}
		result.Fenced = true
		if err = h.record(result, "SOURCE_FENCED", fmt.Sprintf("sourceUuid=%s fenced=%t", r.SourceUUID, result.Fenced)); err != nil {
			return err
		}
		if err = detachReplication(ctx, r.Target.RuntimeID); err != nil {
			return err
		}
		return h.activate(ctx, r, result)
	})
}

func (h *TransitionHandler) record(result *TransitionResult, stage string, details ...string) error {
	if len(details) > 0 {
		if result.StageDetails == nil {
			result.StageDetails = make(map[string]string)
		}
		result.StageDetails[stage] = strings.Join(details, "\n")
	}
	result.Stages[stage] = time.Now().UTC()
	directory := filepath.Join(h.Directory, "transitions")
	if err := os.MkdirAll(directory, 0700); err != nil {
		return fmt.Errorf("전환 단계 원장 경로 오류")
	}
	raw, err := json.Marshal(result)
	if err != nil {
		return err
	}
	file, err := os.CreateTemp(directory, ".stage-")
	if err != nil {
		return fmt.Errorf("전환 단계 원장 생성 실패")
	}
	defer os.Remove(file.Name())
	defer file.Close()
	if _, err = file.Write(raw); err != nil {
		return err
	}
	if err = file.Sync(); err != nil {
		return err
	}
	if err = file.Close(); err != nil {
		return err
	}
	if err = os.Rename(file.Name(), filepath.Join(directory, result.TransitionID+".json")); err != nil {
		return err
	}
	folder, err := os.Open(directory)
	if err != nil {
		return err
	}
	defer folder.Close()
	return folder.Sync()
}

func (h *TransitionHandler) fence(ctx context.Context, source port.InstanceRef) error {
	actual, err := h.Runtime.Inspect(ctx, source)
	if err != nil {
		return fmt.Errorf("차단 대상 소유권 미확인")
	}
	if err = exec.CommandContext(ctx, "docker", "update", "--restart=no", actual.RuntimeID).Run(); err != nil {
		return fmt.Errorf("기존 Primary 재시작 정책 해제 실패")
	}
	if err = h.Runtime.Stop(ctx, source); err != nil {
		// 명령 재실행 대신 아래 실제 상태를 확인한다.
	}
	actual, err = h.Runtime.Inspect(ctx, source)
	if err != nil || actual.State != "exited" {
		return fmt.Errorf("기존 Primary 중지 미확인")
	}
	policy, err := exec.CommandContext(ctx, "docker", "inspect", "--format", "{{.HostConfig.RestartPolicy.Name}}", actual.RuntimeID).Output()
	if err != nil || strings.TrimSpace(string(policy)) != "no" {
		return fmt.Errorf("기존 Primary 재시작 차단 미확인")
	}
	probe, cancel := context.WithTimeout(ctx, time.Second)
	defer cancel()
	if rootSQL(probe, actual.RuntimeID, strings.NewReader("SELECT 1;")) == nil {
		return fmt.Errorf("차단 이후 기존 Primary SQL 접근 가능")
	}
	return nil
}

type serverState struct {
	UUID          string `json:"uuid"`
	GTID          string `json:"gtid"`
	ReadOnly      bool   `json:"readOnly"`
	SuperReadOnly bool   `json:"superReadOnly"`
}

func transitionState(ctx context.Context, container string) (serverState, error) {
	const stateProbeTimeout = 3 * time.Second
	ctx, cancel := context.WithTimeout(ctx, stateProbeTimeout)
	defer cancel()
	var state serverState
	command := rootCommand(ctx, container, "mysql", "--batch", "--raw", "--skip-column-names", "--skip-reconnect")
	command.Stdin = strings.NewReader("SELECT JSON_OBJECT('uuid',@@server_uuid,'gtid',@@GLOBAL.gtid_executed,'readOnly',IF(@@GLOBAL.read_only,CAST('true' AS JSON),CAST('false' AS JSON)),'superReadOnly',IF(@@GLOBAL.super_read_only,CAST('true' AS JSON),CAST('false' AS JSON)));")
	raw, err := command.Output()
	if err != nil || json.Unmarshal(raw, &state) != nil {
		return state, fmt.Errorf("전환 대상 실제 SQL 상태 확인 실패")
	}
	return state, nil
}

func detachReplication(ctx context.Context, container string) error {
	// 적용한 GTID와 업무 데이터는 보존하고, 이전 원본 연결 정보만 제거한다.
	rootSQL(ctx, container, strings.NewReader("STOP REPLICA; RESET REPLICA ALL;"))
	rows, err := accountRows(ctx, container, "SHOW REPLICA STATUS;")
	if err != nil || len(rows) != 0 {
		return fmt.Errorf("승격 대상의 이전 복제 채널 제거 미확인")
	}
	return nil
}

func dataFingerprint(ctx context.Context, container string, schemas []string) (string, error) {
	if _, err := userSchemaSet(schemas); err != nil {
		return "", err
	}
	args := []string{"--no-create-info", "--no-create-db", "--skip-comments", "--skip-triggers", "--skip-extended-insert", "--hex-blob", "--order-by-primary", "--set-gtid-purged=OFF", "--no-tablespaces", "--databases"}
	command := rootCommand(ctx, container, "mysqldump", append(args, schemas...)...)
	digest := sha256.New()
	command.Stdout = digest
	if err := command.Run(); err != nil {
		return "", fmt.Errorf("최종 기준점 전체 데이터 검증 실패")
	}
	return hex.EncodeToString(digest.Sum(nil)), nil
}

func prepareServiceAccount(ctx context.Context, r transitionRequest) error {
	restored, err := serviceGrantSQL(r)
	if err != nil {
		return err
	}
	grants, err := agentmysql.ManagedAdminGrants(r.DatabaseName)
	if err != nil {
		return err
	}
	account := sqlLiteral(r.ServiceUsername) + "@'%'"
	cleanup := ""
	if r.Intent == "PITR_CUTOVER" {
		cleanup = "DROP USER IF EXISTS 'fleetops_recovery_check'@'localhost'; "
	}
	sql := "SET SESSION sql_mode='NO_BACKSLASH_ESCAPES'; SET SESSION sql_log_bin=0; " + cleanup + grants + "CREATE USER IF NOT EXISTS " + account + " IDENTIFIED BY " + sqlLiteral(r.ServicePassword) + "; ALTER USER " + account + " IDENTIFIED BY " + sqlLiteral(r.ServicePassword) + "; GRANT SELECT,INSERT,UPDATE,DELETE ON " + grantSchema(r.DatabaseName) + ".* TO " + account + "; " + restored + " SET SESSION sql_log_bin=1; CREATE TABLE IF NOT EXISTS " + identifier(r.DatabaseName) + ".fleetops_ha_probe(request_id VARCHAR(36) PRIMARY KEY, completed_at TIMESTAMP(6) NOT NULL);"
	return rootSQL(ctx, r.Target.RuntimeID, strings.NewReader(sql))
}

func verifyServiceCommit(ctx context.Context, r transitionRequest) error {
	database, err := openDatabase("fleetops-proxy-"+r.ClusterID, r.ServiceUsername, r.ServicePassword)
	if err != nil {
		return fmt.Errorf("서비스 접속점 확인 실패")
	}
	defer database.Close()
	var uuid string
	if err = database.QueryRowContext(ctx, "SELECT @@server_uuid").Scan(&uuid); err != nil || uuid != r.TargetUUID {
		return fmt.Errorf("서비스 접속점의 새 Primary 신원 미확인")
	}
	// 응답 유실은 미커밋을 뜻하지 않는다. 같은 요청 ID의 실제 결과를 조회한다.
	database.ExecContext(ctx, "INSERT INTO "+identifier(r.DatabaseName)+".fleetops_ha_probe(request_id,completed_at) VALUES(?,CURRENT_TIMESTAMP(6)) ON DUPLICATE KEY UPDATE request_id=request_id", r.TransitionID)
	var count int
	if err = database.QueryRowContext(ctx, "SELECT @@server_uuid,COUNT(*) FROM "+identifier(r.DatabaseName)+".fleetops_ha_probe WHERE request_id=?", r.TransitionID).Scan(&uuid, &count); err != nil || uuid != r.TargetUUID || count != 1 {
		return fmt.Errorf("서비스 commit 결과 재조회 실패")
	}
	return nil
}

func (h *TransitionHandler) activate(ctx context.Context, r transitionRequest, result *TransitionResult) error {
	var err error
	// 후보를 읽기 접속점에서 제외한 뒤 쓰기 역할을 연다. 이전 topology 라우팅 명령은 거절한다.
	off := false
	decision := port.RoutingDecision{ClusterID: r.ClusterID, TopologyVersion: r.TopologyVersion + 1, InstanceID: r.Target.InstanceID,
		SourceInstanceID: r.Target.InstanceID, ProxyRuntimeID: r.ProxyRuntimeID, Mode: "maint", PrimaryReady: &off}
	if err = h.Router.Apply(ctx, decision); err != nil {
		return err
	}
	err = rootSQL(ctx, r.Target.RuntimeID, strings.NewReader("SET PERSIST super_read_only=OFF; SET PERSIST read_only=OFF;"))
	state, readErr := transitionState(ctx, r.Target.RuntimeID)
	if readErr != nil || state.UUID != r.TargetUUID || state.ReadOnly || state.SuperReadOnly {
		return fmt.Errorf("승격 완료 상태 미확인")
	}
	if err = h.record(result, "TARGET_PROMOTED", fmt.Sprintf("serverUuid=%s read_only=%t super_read_only=%t", state.UUID, state.ReadOnly, state.SuperReadOnly)); err != nil {
		return err
	}
	if err = prepareServiceAccount(ctx, r); err != nil {
		return err
	}
	on := true
	decision.PrimaryReady = &on
	routingErr := h.Router.Apply(ctx, decision)
	if err = verifyServiceCommit(ctx, r); err != nil {
		return err
	}
	stage := "ROUTING_APPLIED"
	if routingErr != nil {
		stage = "ROUTING_CONFIRMED_AFTER_RESPONSE_LOSS"
	}
	if err = h.record(result, stage, fmt.Sprintf("proxyRuntimeId=%s targetInstanceId=%s topologyVersion=%d primaryReady=%t", r.ProxyRuntimeID, r.Target.InstanceID, decision.TopologyVersion, *decision.PrimaryReady)); err != nil {
		return err
	}
	if err := ctx.Err(); err != nil {
		return err
	}
	result.ServiceRestored, result.Verified = true, true
	result.Reason = "전환 의도별 데이터·차단·서비스 commit 검증 완료"
	return h.record(result, "SERVICE_COMMITTED", fmt.Sprintf("serverUuid=%s requestId=%s probeRowCount=1 commit=verified", r.TargetUUID, r.TransitionID))
}
