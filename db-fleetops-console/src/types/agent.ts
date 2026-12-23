import type { DateTimeString, Nullable } from "./common";
import type { OperationTaskType, OperationTaskStatus } from "./operationJob";

export type AgentStatus = "ONLINE" | "OFFLINE" | "UNKNOWN" | "DISABLED";

export interface AgentTaskResponse {
  taskId: number;
  agentId: number;
  operationJobId: Nullable<number>;
  taskType: OperationTaskType;
  status: OperationTaskStatus;
  parametersJson: Nullable<string>;
  resultPayloadJson: Nullable<string>;
  errorCode: Nullable<string>;
  errorMessage: Nullable<string>;
  startedAt: Nullable<DateTimeString>;
  completedAt: Nullable<DateTimeString>;
  createdAt: DateTimeString;
}

export interface AgentConsoleResponse {
  agentId: number;
  agentName: string;
  hostname: string;
  ipAddress: string;
  osName: string;
  architecture: string;
  agentVersion: string;
  status: AgentStatus;
  lastHeartbeatAt?: Nullable<DateTimeString>;
  heartbeatDelaySeconds?: Nullable<number>;
  createdAt: DateTimeString;
  updatedAt: DateTimeString;
}

export interface AgentHostMetricResponse {
  metricId: number;
  agentId: number;
  cpuUsagePercent: number;
  memoryUsagePercent: number;
  diskUsagePercent: number;
  collectedAt: DateTimeString;
}

export interface AgentDetailResponse {
  agent: AgentConsoleResponse;
  recentHostMetrics: AgentHostMetricResponse[];
  recentOperationTasks: AgentTaskResponse[];
}
