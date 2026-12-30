import { http } from "./http";

export interface Cluster {
  primaryDatabaseId: number;
  clusterId: string;
  primaryInstanceId: string;
  hostId: string;
  minimumReplicas: number;
  maximumReplicas: number;
  targetReplicas: number;
  topologyVersion: number;
  writePort: number | null;
  readPort: number | null;
  readUsername: string;
  limitation: string;
}

export interface Replica {
  sourceInstanceId: string | null;
  observationFresh: boolean;
  sampledAt: string;
  /** 복제·라우팅 관측 중 먼저 만료되는 서버 시각입니다. */
  validUntil: string | null;
  instanceId: string;
  jobId: number;
  retireJobId: number | null;
  state: string;
  serverUuid: string | null;
  volumeId: string;
  reason: string | null;
  eligible: boolean;
  observedAt: string | null;
  routingState: string;
  evidence: Record<string, unknown>;
  observation: Record<string, unknown>;
}

export interface CreateCluster {
  haPolicy?: HAConfiguration;
  requestId: string;
  primaryInstanceId: string;
  readCredentialRef: string;
  minimumReplicas: number;
  maximumReplicas: number;
}

/** 생성 요청 전에 서버의 전략 저장 지원 여부를 확인합니다. */
export async function getHACapabilities(): Promise<{
  strategies: FailoverStrategy[];
  atomicClusterPolicy: boolean;
}> {
  return (await http.get("/api/ha-capabilities")).data;
}

export async function listClusters(signal?: AbortSignal) {
  return (await http.get<Cluster[]>("/api/clusters", { signal })).data;
}

export async function createCluster(request: CreateCluster) {
  return (await http.post<Cluster>("/api/clusters", request)).data;
}

export async function listReplicas(clusterId: string, signal?: AbortSignal) {
  return (
    await http.get<Replica[]>(`/api/clusters/${clusterId}/replicas`, { signal })
  ).data;
}

export async function createReplica(cluster: Cluster, requestId: string) {
  return (
    await http.post<Replica>(`/api/clusters/${cluster.clusterId}/replicas`, {
      requestId,
      targetHostId: cluster.hostId,
      sourceInstanceId: cluster.primaryInstanceId,
      seedScope: "INSTANCE_USER_DATA",
    })
  ).data;
}

export async function retireReplica(
  clusterId: string,
  instanceId: string,
  requestId: string,
) {
  return (
    await http.post<Replica>(
      `/api/clusters/${clusterId}/replicas/${instanceId}/retire`,
      {
        requestId,
        drainTimeoutSeconds: 10,
      },
    )
  ).data;
}

export interface TransitionRun {
  id: string;
  jobId: number;
  intent: string;
  strategy?: FailoverStrategy;
  dataLossPossible?: boolean;
  state: string;
  sourceInstanceId: string;
  targetInstanceId: string;
  topologyVersion: number;
  policyVersion: number;
  mutationStarted: boolean;
  serviceRestored: boolean;
  protectionState: string;
  protectionReason: string | null;
  protectionBackupJobId: number | null;
  protectionRestoredAt: string | null;
  createdAt: string;
  serviceRestoredAt: string | null;
  reason: string;
  evidenceJson: string | null;
}

export interface HATiming {
  intervalMillis: number;
  sqlTimeoutMillis: number;
  freshnessMillis: number;
  failureThreshold: number;
  recoveryThreshold: number;
}

export type FailoverStrategy = "LOSSLESS" | "BEST_EFFORT";

/** 자동 Failover와 전환 전략을 하나의 요청으로 저장하는 설정입니다. */
export interface HAConfiguration extends HATiming {
  enabled: boolean;
  strategy: FailoverStrategy;
  dataLossAccepted: boolean;
  expectedPolicyVersion?: number;
}

export interface HAStatus {
  clusterId: string;
  primaryInstanceId: string;
  topologyVersion: number;
  sampledAt: string;
  policy: HATiming & {
    enabled: boolean;
    version: number;
    strategy?: FailoverStrategy;
    dataLossAccepted?: boolean;
  };
  assessment: { state: string; reason: string };
  paths: Record<
    string,
    {
      known: boolean;
      failures: number;
      successes: number;
      probeIds: string[];
      observedAt: string | null;
      validUntil: string | null;
    }
  >;
  statistics: {
    attempts: number;
    serviceRestored: number;
    blocked: number;
    requiresInspection: number;
    inProgress: number;
  };
  incidents: {
    id: string;
    state: string;
    reason: string;
    jobId: number | null;
  }[];
  transitions: TransitionRun[];
}

export async function getHAStatus(clusterId: string, signal?: AbortSignal) {
  return (await http.get<HAStatus>(`/api/clusters/${clusterId}/ha`, { signal }))
    .data;
}

/** 정책 버전과 데이터 유실 동의를 함께 전달합니다. */
export async function configureHA(clusterId: string, policy: HAConfiguration) {
  return (
    await http.put<HAStatus["policy"]>(
      `/api/clusters/${clusterId}/ha-policy`,
      policy,
    )
  ).data;
}

export async function requestSwitchover(
  clusterId: string,
  requestId: string,
  targetInstanceId: string,
  topologyVersion: number,
) {
  return (
    await http.post<TransitionRun>(`/api/clusters/${clusterId}/switchover`, {
      requestId,
      targetInstanceId,
      topologyVersion,
    })
  ).data;
}

export interface ReadScaling {
  enabled: boolean;
  policyVersion: number;
  scaleOutCpuPercent: number;
  scaleInCpuPercent: number;
  scaleOutDiskReadMiB: number;
  outSeconds: number;
  inSeconds: number;
  cooldownSeconds: number;
  reason: string;
  expansionEffectReason?: string | null;
  lastScaleOutBlockedReason?: string | null;
  lastScaleOutBlockedAt?: string | null;
  pendingJobId: number | null;
  expansionPaused: boolean;
  target: number;
  ready: number;
  allocated: number;
  sample: {
    end: string;
    averageCpuPercent: number;
    maxCpuPercent: number;
    maxDiskReadMiBPerSecond: number | null;
    selectPerSecond: number;
    activeQueries: number;
    hostCpuPercent: number;
    hostMemoryAvailableBytes: number;
  } | null;
}

export interface ReadScalingConfiguration {
  enabled: boolean;
  scaleOutCpuPercent: number;
  scaleInCpuPercent: number;
  scaleOutDiskReadMiB: number;
  outSeconds: number;
  inSeconds: number;
  cooldownSeconds: number;
}

export async function getReadScaling(id: string, signal?: AbortSignal) {
  return (
    await http.get<ReadScaling>(`/api/clusters/${id}/read-scaling`, { signal })
  ).data;
}

export async function configureReadScaling(
  id: string,
  request: ReadScalingConfiguration,
) {
  return (
    await http.put<ReadScaling>(`/api/clusters/${id}/read-scaling`, request)
  ).data;
}
