import { http } from './http';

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
  requestId: string;
  primaryInstanceId: string;
  readCredentialRef: string;
  minimumReplicas: number;
  maximumReplicas: number;
}

export async function listClusters() {
  return (await http.get<Cluster[]>('/api/clusters')).data;
}

export async function createCluster(request: CreateCluster) {
  return (await http.post<Cluster>('/api/clusters', request)).data;
}

export async function listReplicas(clusterId: string) {
  return (await http.get<Replica[]>(`/api/clusters/${clusterId}/replicas`)).data;
}

export async function createReplica(cluster: Cluster, requestId: string) {
  return (await http.post<Replica>(`/api/clusters/${cluster.clusterId}/replicas`, {
    requestId,
    targetHostId: cluster.hostId,
    sourceInstanceId: cluster.primaryInstanceId,
    seedScope: 'INSTANCE_USER_DATA',
  })).data;
}

export async function retireReplica(clusterId: string, instanceId: string, requestId: string) {
  return (await http.post<Replica>(`/api/clusters/${clusterId}/replicas/${instanceId}/retire`, {
    requestId, drainTimeoutSeconds: 10,
  })).data;
}

export interface TransitionRun {
  id: string;
  jobId: number;
  intent: string;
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

export interface HAStatus {
  policy: HATiming & { enabled: boolean; version: number };
  assessment: { state: string; reason: string };
  paths: Record<string, { known: boolean; failures: number; successes: number; probeIds: string[] }>;
  statistics: { attempts: number; serviceRestored: number; blocked: number; requiresInspection: number; inProgress: number };
  incidents: { id: string; state: string; reason: string; jobId: number | null }[];
  transitions: TransitionRun[];
}

export async function getHAStatus(clusterId: string) {
  return (await http.get<HAStatus>(`/api/clusters/${clusterId}/ha`)).data;
}

export async function configureHA(clusterId: string, enabled: boolean, timing?: HATiming) {
  return (await http.put(`/api/clusters/${clusterId}/ha-policy`, { enabled, ...timing })).data;
}

export async function requestSwitchover(clusterId: string, requestId: string, targetInstanceId: string, topologyVersion: number) {
  return (await http.post<TransitionRun>(`/api/clusters/${clusterId}/switchover`, {
    requestId, targetInstanceId, topologyVersion,
  })).data;
}

export interface ReadScaling {
  enabled: boolean;
  policyVersion: number;
  reporterId: string | null;
  capacityPerReplica: number;
  targetP95Millis: number;
  outSeconds: number;
  inSeconds: number;
  cooldownSeconds: number;
  reason: string;
  pendingJobId: number | null;
  expansionPaused: boolean;
  target: number;
  ready: number;
  allocated: number;
  sample: { start: string; end: string; offered: number; completed: number; errors: number; inFlight: number; p95Millis: number | null } | null;
}

export interface ReadScalingConfiguration {
  enabled: boolean;
  reporterId: string;
  reporterToken?: string;
  capacityPerReplica: number;
  targetP95Millis: number;
  outSeconds: number;
  inSeconds: number;
  cooldownSeconds: number;
}

export async function getReadScaling(id: string) {
  return (await http.get<ReadScaling>(`/api/clusters/${id}/read-scaling`)).data;
}

export async function configureReadScaling(id: string, request: ReadScalingConfiguration) {
  return (await http.put<ReadScaling>(`/api/clusters/${id}/read-scaling`, request)).data;
}
