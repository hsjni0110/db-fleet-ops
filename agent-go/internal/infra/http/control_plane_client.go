package http

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"time"

	"db-fleetops-agent/internal/domain"
	"db-fleetops-agent/internal/port"
)

const controlPlaneRequestTimeout = 5 * time.Second

// ControlPlaneClient는 에이전트 HTTP 통신 규약을 구현하고 인증에 사용할 식별 정보를 보관합니다.
type ControlPlaneClient struct {
	baseURL    string
	httpClient *http.Client
	agentID    int64
	agentToken string
}

// NewControlPlaneClient는 HTTP 제한 시간이 5초이며 등록된 식별 정보가 없는 제어 서버 클라이언트를 생성합니다.
func NewControlPlaneClient(
	baseURL string,
) *ControlPlaneClient {
	return &ControlPlaneClient{
		baseURL: baseURL,
		httpClient: &http.Client{
			Timeout: controlPlaneRequestTimeout,
		},
	}
}

type registerAgentRequest struct {
	AgentName    string `json:"agentName"`
	Hostname     string `json:"hostname"`
	IPAddress    string `json:"ipAddress"`
	OSName       string `json:"osName"`
	Architecture string `json:"architecture"`
	AgentVersion string `json:"agentVersion"`
}

type registerAgentResponse struct {
	AgentID    int64  `json:"agentId"`
	AgentToken string `json:"agentToken"`
	Status     string `json:"status"`
}

// RegisterAgent는 호스트 정보를 등록하고 성공 시 반환된 에이전트 ID와 토큰을 보관합니다.
func (c *ControlPlaneClient) RegisterAgent(
	ctx context.Context,
	agentInfo domain.AgentInfo,
) (port.RegistrationResult, error) {
	requestBody := registerAgentRequest{
		AgentName:    agentInfo.AgentName,
		Hostname:     agentInfo.Hostname,
		IPAddress:    agentInfo.IPAddress,
		OSName:       agentInfo.OSName,
		Architecture: agentInfo.Architecture,
		AgentVersion: agentInfo.AgentVersion,
	}

	var responseBody registerAgentResponse

	err := c.postJSON(
		ctx,
		"/internal/v1/agents/register",
		requestBody,
		&responseBody,
	)

	if err != nil {
		return port.RegistrationResult{}, err
	}

	c.agentID = responseBody.AgentID
	c.agentToken = responseBody.AgentToken

	return port.RegistrationResult{
		AgentID:    responseBody.AgentID,
		AgentToken: responseBody.AgentToken,
		Status:     responseBody.Status,
	}, nil
}

type heartbeatRequest struct {
	AgentToken         string  `json:"agentToken"`
	CPUUsagePercent    float64 `json:"cpuUsagePercent"`
	MemoryUsagePercent float64 `json:"memoryUsagePercent"`
	DiskUsagePercent   float64 `json:"diskUsagePercent"`
}

// SendHeartbeat는 현재 인증 정보로 생존 상태를 전송하며, 사용률 지표는 0으로 전송합니다.
// 등록된 식별 정보가 없으면 거부하며, 현재 전송 형식에는 agentInfo를 포함하지 않습니다.
func (c *ControlPlaneClient) SendHeartbeat(
	ctx context.Context,
	agentInfo domain.AgentInfo,
) error {
	if c.agentID == 0 || c.agentToken == "" {
		return fmt.Errorf("agent is not registered")
	}

	requestBody := heartbeatRequest{
		AgentToken:         c.agentToken,
		CPUUsagePercent:    0.0,
		MemoryUsagePercent: 0.0,
		DiskUsagePercent:   0.0,
	}

	path := fmt.Sprintf(
		"/internal/v1/agents/%d/heartbeats",
		c.agentID,
	)

	var responseBody map[string]any

	return c.postJSON(
		ctx,
		path,
		requestBody,
		&responseBody,
	)
}

func (c *ControlPlaneClient) postJSON(
	ctx context.Context,
	path string,
	requestBody any,
	responseBody any,
) error {
	bodyBytes, err := json.Marshal(requestBody)

	if err != nil {
		return err
	}

	request, err := http.NewRequestWithContext(
		ctx,
		http.MethodPost,
		c.baseURL+path,
		bytes.NewReader(bodyBytes),
	)

	if err != nil {
		return err
	}

	request.Header.Set(
		"Content-Type",
		"application/json",
	)

	response, err := c.httpClient.Do(request)

	if err != nil {
		return err
	}

	defer response.Body.Close()

	if response.StatusCode < 200 || response.StatusCode >= 300 {
		if response.StatusCode == http.StatusConflict {
			return port.ErrTaskExecutionConflict
		}
		return fmt.Errorf(
			"control plane returned non-2xx status: %d",
			response.StatusCode,
		)
	}

	if responseBody == nil {
		return nil
	}

	return json.NewDecoder(response.Body).Decode(responseBody)
}

type nextTaskResponse struct {
	HasTask          bool   `json:"hasTask"`
	TaskID           int64  `json:"taskId"`
	TaskType         string `json:"taskType"`
	ParametersJSON   string `json:"parametersJson"`
	ExecutionAttempt int    `json:"executionAttempt"`
	CredentialID     int64  `json:"credentialId"`
}

// FetchNextTask는 현재 식별 정보로 다음 작업을 할당받으며, 작업이 없으면 nil을 반환합니다.
func (c *ControlPlaneClient) FetchNextTask(
	ctx context.Context,
) (*port.Task, error) {
	if c.agentID == 0 || c.agentToken == "" {
		return nil, fmt.Errorf("agent is not registered")
	}

	path := fmt.Sprintf(
		"/internal/v1/agents/%d/tasks/next?agentToken=%s",
		c.agentID,
		c.agentToken,
	)

	var responseBody nextTaskResponse

	err := c.postJSON(
		ctx,
		path,
		struct{}{},
		&responseBody,
	)

	if err != nil {
		return nil, err
	}

	if !responseBody.HasTask {
		return nil, nil
	}

	return &port.Task{
		TaskID:           responseBody.TaskID,
		TaskType:         responseBody.TaskType,
		ParametersJSON:   responseBody.ParametersJSON,
		ExecutionAttempt: responseBody.ExecutionAttempt,
		CredentialID:     responseBody.CredentialID,
	}, nil
}

type taskCredentialResponse struct {
	ServiceUsername string `json:"serviceUsername"`
	ServicePassword string `json:"servicePassword"`
	Username        string `json:"username"`
	Password        string `json:"password"`
}

// ResolveTaskCredential은 지정된 실행 시도에 허가된 인증 정보를 조회하며, 충돌 시 ErrTaskExecutionConflict를 반환합니다.
func (c *ControlPlaneClient) ResolveTaskCredential(ctx context.Context, taskID int64,
	executionAttempt int) (port.TaskCredential, error) {
	path := fmt.Sprintf("/internal/v1/agents/%d/tasks/%d/credential", c.agentID, taskID)
	request := renewTaskLeaseRequest{AgentToken: c.agentToken, ExecutionAttempt: executionAttempt}
	var response taskCredentialResponse
	if err := c.postJSON(ctx, path, request, &response); err != nil {
		return port.TaskCredential{}, err
	}
	return port.TaskCredential{Username: response.Username, Password: response.Password, ServiceUsername: response.ServiceUsername, ServicePassword: response.ServicePassword}, nil
}

type taskTokenRequest struct {
	AgentToken string `json:"agentToken"`
}

type renewTaskLeaseRequest struct {
	AgentToken       string `json:"agentToken"`
	ExecutionAttempt int    `json:"executionAttempt"`
}

// RenewTaskLease는 지정된 실행 시도의 임대를 갱신하며, 실행 시도가 거부되면 ErrTaskExecutionConflict를 반환합니다.
func (c *ControlPlaneClient) RenewTaskLease(
	ctx context.Context,
	taskID int64,
	executionAttempt int,
) error {
	path := fmt.Sprintf(
		"/internal/v1/agents/%d/tasks/%d/lease",
		c.agentID,
		taskID,
	)

	requestBody := renewTaskLeaseRequest{
		AgentToken:       c.agentToken,
		ExecutionAttempt: executionAttempt,
	}

	var responseBody map[string]any

	return c.postJSON(
		ctx,
		path,
		requestBody,
		&responseBody,
	)
}

type completeTaskRequest struct {
	AgentToken        string `json:"agentToken"`
	ResultPayloadJSON string `json:"resultPayloadJson"`
	ExecutionAttempt  int    `json:"executionAttempt"`
	ResultReportID    string `json:"resultReportId"`
}

// CompleteTask는 서버의 중복 처리를 막기 위해 실행 시도와 보고 ID를 포함한 성공 결과 JSON을 보고합니다.
func (c *ControlPlaneClient) CompleteTask(
	ctx context.Context,
	taskID int64,
	executionAttempt int,
	resultReportID string,
	resultPayloadJSON string,
) error {
	path := fmt.Sprintf(
		"/internal/v1/agents/%d/tasks/%d/complete",
		c.agentID,
		taskID,
	)

	requestBody := completeTaskRequest{
		AgentToken:        c.agentToken,
		ResultPayloadJSON: resultPayloadJSON,
		ExecutionAttempt:  executionAttempt,
		ResultReportID:    resultReportID,
	}

	var responseBody map[string]any

	return c.postJSON(
		ctx,
		path,
		requestBody,
		&responseBody,
	)
}

type failTaskRequest struct {
	AgentToken       string `json:"agentToken"`
	ErrorCode        string `json:"errorCode"`
	ErrorMessage     string `json:"errorMessage"`
	ExecutionAttempt int    `json:"executionAttempt"`
	ResultReportID   string `json:"resultReportId"`
}

// FailTask는 서버의 중복 처리를 막기 위해 오류와 보고 ID를 포함한 실행 실패를 보고합니다.
func (c *ControlPlaneClient) FailTask(
	ctx context.Context,
	taskID int64,
	executionAttempt int,
	resultReportID string,
	errorCode string,
	errorMessage string,
) error {
	path := fmt.Sprintf(
		"/internal/v1/agents/%d/tasks/%d/fail",
		c.agentID,
		taskID,
	)

	requestBody := failTaskRequest{
		AgentToken:       c.agentToken,
		ErrorCode:        errorCode,
		ErrorMessage:     errorMessage,
		ExecutionAttempt: executionAttempt,
		ResultReportID:   resultReportID,
	}

	var responseBody map[string]any

	return c.postJSON(
		ctx,
		path,
		requestBody,
		&responseBody,
	)
}

// SetAgentIdentity는 이후 HTTP 요청에 사용할 식별 정보를 교체하며, 인증 정보를 영구 저장하지 않습니다.
func (c *ControlPlaneClient) SetAgentIdentity(
	agentID int64,
	agentToken string,
) {
	c.agentID = agentID
	c.agentToken = agentToken
}
