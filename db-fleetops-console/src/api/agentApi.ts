import { http } from "./http";
import type {
  AgentHeartbeatRequest,
  AgentHeartbeatResponse,
  AgentConsoleResponse,
  AgentDetailResponse,
  AgentRegisterRequest,
  AgentRegisterResponse,
  AgentTaskResponse,
  CompleteAgentTaskRequest,
  FailAgentTaskRequest,
} from "../types";

/** 등록된 에이전트 목록과 현재 콘솔 상태를 조회합니다. */
export async function getAgents(): Promise<AgentConsoleResponse[]> {
  const response = await http.get<AgentConsoleResponse[]>("/api/v1/agents");

  return response.data;
}

/** 한 에이전트의 정보와 콘솔에서 제공하는 작업 상세를 조회합니다. */
export async function getAgentDetail(agentId: number): Promise<AgentDetailResponse> {
  const response = await http.get<AgentDetailResponse>(`/api/v1/agents/${agentId}`);

  return response.data;
}

/** 에이전트를 등록하고 이후 에이전트 API 호출에 필요한 인증 정보를 반환합니다. */
export async function registerAgent(
  request: AgentRegisterRequest,
): Promise<AgentRegisterResponse> {
  const response = await http.post<AgentRegisterResponse>(
    "/internal/v1/agents/register",
    request,
  );

  return response.data;
}

/** 요청의 에이전트 토큰으로 에이전트의 생존 상태와 보고된 기능 정보를 기록합니다. */
export async function sendAgentHeartbeat(
  agentId: number,
  request: AgentHeartbeatRequest,
): Promise<AgentHeartbeatResponse> {
  const response = await http.post<AgentHeartbeatResponse>(
    `/internal/v1/agents/${agentId}/heartbeats`,
    request,
  );

  return response.data;
}

/** 작업 결과를 보고하고 할당된 에이전트 작업을 완료 처리합니다. */
export async function completeAgentTask(
  agentId: number,
  taskId: number,
  request: CompleteAgentTaskRequest,
): Promise<AgentTaskResponse> {
  const response = await http.post<AgentTaskResponse>(
    `/internal/v1/agents/${agentId}/tasks/${taskId}/complete`,
    request,
  );

  return response.data;
}

/** 에이전트 작업의 실패와 진단 상세를 보고합니다. */
export async function failAgentTask(
  agentId: number,
  taskId: number,
  request: FailAgentTaskRequest,
): Promise<AgentTaskResponse> {
  const response = await http.post<AgentTaskResponse>(
    `/internal/v1/agents/${agentId}/tasks/${taskId}/fail`,
    request,
  );

  return response.data;
}
