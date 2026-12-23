import { http } from './http';

export interface ManagedInstance {
  instanceId: string;
  hostId: string;
  databaseId: number;
  jobId: number;
  retireJobId: number | null;
  state: string;
  serverUuid: string | null;
  volumeId: string;
  runtimeId: string | null;
  internalHost: string;
  publishedPort: number | null;
  serviceUsername: string;
  reason: string | null;
}

export interface ProvisionHost {
  hostId: string;
  agentId: number;
  cpuBudget: number;
  memoryBudgetBytes: number;
  storageBudgetBytes: number;
}

export interface ProvisionProfile {
  id: string;
  image: string;
}

export interface ProvisionRequest {
  requestId: string;
  hostId: string;
  profileId: string;
  databaseName: string;
  credentialRef: string;
}

/** 관리형 DB 목록과 각 DB의 최근 구축·정리 상태를 조회한다. */
export async function listManagedInstances(): Promise<ManagedInstance[]> {
  return (await http.get<ManagedInstance[]>('/api/instances')).data;
}

/** 구축 가능한 호스트와 추가 생성 예산을 조회한다. */
export async function listProvisionHosts(): Promise<ProvisionHost[]> {
  return (await http.get<ProvisionHost[]>('/api/instance-hosts')).data;
}

/** 서버가 제공하는 검증된 구축 프로필을 조회한다. */
export async function listProvisionProfiles(): Promise<ProvisionProfile[]> {
  return (await http.get<ProvisionProfile[]>('/api/instance-profiles')).data;
}

/** 서비스 계정을 저장하고 구축 요청에 사용할 자격 증명 참조를 반환한다. */
export async function storeServiceCredential(username: string, password: string): Promise<{ credentialRef: string }> {
  return (await http.post<{ credentialRef: string }>('/api/instance-credentials', { username, password })).data;
}

/** 전달받은 요청 식별자를 유지하여 구축을 요청한다. 재시도 시 동일한 요청을 전달한다. */
export async function provisionInstance(request: ProvisionRequest): Promise<ManagedInstance> {
  return (await http.post<ManagedInstance>('/api/instances', request)).data;
}

/** 현재 상태를 전제로 컨테이너 정리를 요청하며 데이터 볼륨은 보존한다. */
export async function retireInstance(instance: ManagedInstance): Promise<ManagedInstance> {
  return (await http.post<ManagedInstance>(`/api/instances/${instance.instanceId}/retire`, {
    requestId: crypto.randomUUID(),
    retainVolume: true,
    expectedState: instance.state,
  })).data;
}

/** 호스트의 추가 생성 예산을 저장한다. 메모리와 저장 공간은 바이트 단위다. */
export async function setHostBudget(hostId: string, cpu: number, memoryBytes: number, storageBytes: number): Promise<void> {
  await http.put(`/api/v1/hosts/${hostId}/budget`, { cpu, memoryBytes, storageBytes });
}
