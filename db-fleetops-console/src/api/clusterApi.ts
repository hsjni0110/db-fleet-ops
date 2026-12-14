import { http } from './http';

export interface Cluster {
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
