import { http } from "./http";
import type {
  AgentConsoleResponse,
  AgentDetailResponse,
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
