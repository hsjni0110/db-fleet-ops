package application

import (
	"context"
	"encoding/json"
	"errors"
	"log"
	"time"

	"db-fleetops-agent/internal/domain"
	"db-fleetops-agent/internal/port"
)

const (
	defaultLeaseRenewalInterval = 20 * time.Second
	defaultTaskLeaseDuration    = 60 * time.Second
)

// TaskDispatcher는 할당받은 작업을 실행하고 JSON 결과 또는 실행 오류를 반환합니다.
type TaskDispatcher interface {
	Dispatch(
		ctx context.Context,
		task port.Task,
	) (string, error)
}

// AgentService는 등록, 하트비트, 작업 임대, 실행, 결과 보고를 조정합니다.
type AgentService struct {
	Monitor              *InstanceMonitor
	ReplicationMonitor   *ReplicationMonitor
	HAMonitor            *HAMonitor
	ProtectionLoop       func(context.Context)
	registrationPort     port.RegistrationPort
	heartbeatPort        port.HeartbeatPort
	taskPort             port.TaskPort
	linuxInfoPort        port.LinuxInfoPort
	taskDispatcher       TaskDispatcher
	stateStorePort       port.AgentStateStorePort
	identityPort         port.AgentIdentityPort
	leaseRenewalInterval time.Duration
	taskLeaseDuration    time.Duration
}

// NewAgentService는 기본 임대 시간 설정으로 에이전트 포트를 연결하며 입출력을 수행하지 않습니다.
func NewAgentService(
	registrationPort port.RegistrationPort,
	heartbeatPort port.HeartbeatPort,
	taskPort port.TaskPort,
	linuxInfoPort port.LinuxInfoPort,
	taskDispatcher TaskDispatcher,
	stateStorePort port.AgentStateStorePort,
	identityPort port.AgentIdentityPort,
) *AgentService {
	return &AgentService{
		registrationPort:     registrationPort,
		heartbeatPort:        heartbeatPort,
		taskPort:             taskPort,
		linuxInfoPort:        linuxInfoPort,
		taskDispatcher:       taskDispatcher,
		stateStorePort:       stateStorePort,
		identityPort:         identityPort,
		leaseRenewalInterval: defaultLeaseRenewalInterval,
		taskLeaseDuration:    defaultTaskLeaseDuration,
	}
}

// Register는 호스트 정보를 수집해 등록하며, 반환된 식별 정보를 영구 저장하지 않습니다.
func (s *AgentService) Register(
	ctx context.Context,
) error {
	agentInfo, err := s.linuxInfoPort.CollectAgentInfo(ctx)

	if err != nil {
		return err
	}

	result, err := s.registrationPort.RegisterAgent(
		ctx,
		agentInfo,
	)

	if err != nil {
		return err
	}

	log.Printf(
		"agent_registered agentId=%d status=%s",
		result.AgentID,
		result.Status,
	)

	return nil
}

// RegisterIfNeeded는 기존 식별 정보를 읽거나 새로 등록해 저장한 뒤 인증 정보를 설정합니다.
func (s *AgentService) RegisterIfNeeded(
	ctx context.Context,
) error {
	state, err := s.stateStorePort.Load(ctx)

	if err != nil {
		return err
	}

	if !state.IsEmpty() {
		s.identityPort.SetAgentIdentity(
			state.AgentID,
			state.AgentToken,
		)

		log.Printf(
			"agent_identity_loaded agentId=%d",
			state.AgentID,
		)

		return nil
	}

	agentInfo, err := s.linuxInfoPort.CollectAgentInfo(ctx)

	if err != nil {
		return err
	}

	result, err := s.registrationPort.RegisterAgent(
		ctx,
		agentInfo,
	)

	if err != nil {
		return err
	}

	newState := domain.AgentState{
		AgentID:    result.AgentID,
		AgentToken: result.AgentToken,
	}

	if err := s.stateStorePort.Save(
		ctx,
		newState,
	); err != nil {
		return err
	}

	s.identityPort.SetAgentIdentity(
		result.AgentID,
		result.AgentToken,
	)

	log.Printf(
		"agent_registered_and_state_saved agentId=%d status=%s",
		result.AgentID,
		result.Status,
	)

	return nil
}

// SendHeartbeat는 호스트 정보를 수집해 하트비트를 전송하며, 수집 또는 통신 오류를 반환합니다.
func (s *AgentService) SendHeartbeat(
	ctx context.Context,
) error {
	agentInfo, err := s.linuxInfoPort.CollectAgentInfo(ctx)

	if err != nil {
		return err
	}

	err = s.heartbeatPort.SendHeartbeat(
		ctx,
		agentInfo,
	)

	if err != nil {
		return err
	}

	log.Printf(
		"heartbeat_sent agentName=%s hostname=%s version=%s",
		agentInfo.AgentName,
		agentInfo.Hostname,
		agentInfo.AgentVersion,
	)

	return nil
}

// PollAndHandleTask는 최대 한 개의 작업을 할당받아 실행 중 임대를 갱신하고 결과를 보고합니다.
// 실행 권한을 잃으면 실행을 취소하고 해당 실행 시도의 결과를 보고하지 않습니다.
func (s *AgentService) PollAndHandleTask(
	ctx context.Context,
) error {
	if executor, ok := s.taskDispatcher.(*ManagedOperationExecutor); ok {
		if err := executor.Flush(ctx, s.taskPort); err != nil {
			return err
		}
	}
	nextTask, err := s.taskPort.FetchNextTask(ctx)

	if err != nil {
		return err
	}

	if nextTask == nil {
		log.Print("agent_task_not_found")
		return nil
	}

	log.Printf(
		"agent_task_received taskId=%d taskType=%s",
		nextTask.TaskID,
		nextTask.TaskType,
	)

	taskContext, cancelTask := context.WithCancel(ctx)
	defer cancelTask()
	leaseDone := make(chan struct{})
	leaseLost := make(chan struct{}, 1)
	go s.maintainTaskLease(taskContext, *nextTask, cancelTask, leaseDone, leaseLost)
	if nextTask.CredentialID != 0 {
		credential, resolveErr := s.taskPort.ResolveTaskCredential(taskContext, nextTask.TaskID,
			nextTask.ExecutionAttempt)
		if resolveErr != nil {
			cancelTask()
			<-leaseDone
			if errors.Is(resolveErr, port.ErrTaskExecutionConflict) {
				return nil
			}
			return resolveErr
		}
		if err := addCredentialToParameters(nextTask, credential); err != nil {
			cancelTask()
			<-leaseDone
			return err
		}
	}
	resultPayload, err := s.taskDispatcher.Dispatch(
		taskContext,
		*nextTask,
	)
	cancelTask()
	<-leaseDone
	select {
	case <-leaseLost:
		log.Printf("agent_task_abandoned taskId=%d executionAttempt=%d",
			nextTask.TaskID, nextTask.ExecutionAttempt)
		return nil
	default:
	}

	if executor, ok := s.taskDispatcher.(*ManagedOperationExecutor); ok && nextTask.TaskType != "COLLECT_LINUX_STATUS" {
		if err != nil {
			return err
		}
		return executor.Flush(ctx, s.taskPort)
	}
	if err != nil {
		resultReportID, idErr := newResultReportID()
		if idErr != nil {
			return idErr
		}
		failErr := s.taskPort.FailTask(
			ctx,
			nextTask.TaskID,
			nextTask.ExecutionAttempt,
			resultReportID,
			"TASK_EXECUTION_FAILED",
			err.Error(),
		)

		if failErr != nil {
			return failErr
		}

		return err
	}

	resultReportID, err := newResultReportID()
	if err != nil {
		return err
	}
	if err := s.taskPort.CompleteTask(
		ctx,
		nextTask.TaskID,
		nextTask.ExecutionAttempt,
		resultReportID,
		resultPayload,
	); err != nil {
		return err
	}

	log.Printf(
		"agent_task_completed taskId=%d taskType=%s",
		nextTask.TaskID,
		nextTask.TaskType,
	)

	return nil
}

func addCredentialToParameters(task *port.Task, credential port.TaskCredential) error {
	var parameters map[string]any
	if err := json.Unmarshal([]byte(task.ParametersJSON), &parameters); err != nil {
		return err
	}
	if parameters == nil {
		return errors.New("Task 입력은 JSON 객체여야 합니다")
	}
	parameters["username"] = credential.Username
	parameters["password"] = credential.Password
	if credential.ServiceUsername != "" {
		parameters["serviceUsername"] = credential.ServiceUsername
		parameters["servicePassword"] = credential.ServicePassword
	}
	encoded, err := json.Marshal(parameters)
	if err != nil {
		return err
	}
	task.ParametersJSON = string(encoded)
	return nil
}

func (s *AgentService) maintainTaskLease(ctx context.Context, task port.Task,
	cancelTask context.CancelFunc, done chan<- struct{}, leaseLost chan<- struct{}) {
	defer close(done)
	ticker := time.NewTicker(s.leaseRenewalInterval)
	defer ticker.Stop()
	lastSuccess := time.Now()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			err := s.taskPort.RenewTaskLease(ctx, task.TaskID, task.ExecutionAttempt)
			if err == nil {
				lastSuccess = time.Now()
				continue
			}
			if errors.Is(err, port.ErrTaskExecutionConflict) || time.Since(lastSuccess) >= s.taskLeaseDuration {
				leaseLost <- struct{}{}
				cancelTask()
				return
			}
			log.Printf("task_lease_renewal_failed taskId=%d executionAttempt=%d error=%v",
				task.TaskID, task.ExecutionAttempt, err)
		}
	}
}

// Run은 하트비트와 작업 폴링을 시작하고 취소될 때까지 실행합니다.
// 폴링 오류는 로그에 기록하고 관측과 하트비트는 계속 실행합니다.
func (s *AgentService) Run(
	ctx context.Context,
	heartbeatInterval time.Duration,
	pollInterval time.Duration,
	leaseRenewalInterval time.Duration,
	taskLeaseDuration time.Duration,
) error {
	s.leaseRenewalInterval = leaseRenewalInterval
	s.taskLeaseDuration = taskLeaseDuration
	heartbeatContext, stopHeartbeat := context.WithCancel(ctx)
	defer stopHeartbeat()
	go s.runHeartbeatLoop(heartbeatContext, heartbeatInterval)
	if s.HAMonitor != nil {
		done := make(chan struct{})
		go func() { defer close(done); s.HAMonitor.Run(heartbeatContext) }()
		defer func() { stopHeartbeat(); <-done }()
	}
	if s.ReplicationMonitor != nil {
		done := make(chan struct{})
		go func() { defer close(done); s.ReplicationMonitor.Run(heartbeatContext) }()
		defer func() { stopHeartbeat(); <-done }()
	}
	if s.ProtectionLoop != nil {
		done := make(chan struct{})
		go func() { defer close(done); s.ProtectionLoop(heartbeatContext) }()
		defer func() { stopHeartbeat(); <-done }()
	}
	if s.Monitor != nil {
		done := make(chan struct{})
		go func() { defer close(done); s.Monitor.Run(heartbeatContext) }()
		defer func() { stopHeartbeat(); <-done }()
	}
	pollTicker := time.NewTicker(pollInterval)

	defer pollTicker.Stop()

	if err := s.PollAndHandleTask(ctx); err != nil {
		log.Printf("task_polling_failed error=%v", err)
	}

	for {
		select {
		case <-ctx.Done():
			log.Print("agent_runtime_stopped")
			return nil

		case <-pollTicker.C:
			if err := s.PollAndHandleTask(ctx); err != nil {
				log.Printf("task_polling_failed error=%v", err)
			}
		}
	}
}

func (s *AgentService) runHeartbeatLoop(ctx context.Context, interval time.Duration) {
	if err := s.SendHeartbeat(ctx); err != nil {
		log.Printf("heartbeat_failed error=%v", err)
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			if err := s.SendHeartbeat(ctx); err != nil {
				log.Printf("heartbeat_failed error=%v", err)
			}
		}
	}
}
