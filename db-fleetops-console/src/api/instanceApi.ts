import { http } from './http';
export interface ManagedInstance {
  instanceId: string; hostId: string; databaseId: number; jobId: number; retireJobId: number | null;
  state: string; serverUuid: string | null; volumeId: string; runtimeId: string | null;
  internalHost: string; publishedPort: number | null; serviceUsername: string; reason: string | null;
}
export interface ProvisionHost { hostId: string; agentId: number; cpuBudget: number; memoryBudgetBytes: number; storageBudgetBytes: number }
export interface ProvisionRequest {requestId: string;hostId: string;profileId: string;databaseName: string;credentialRef: string}
export async function listManagedInstances() { return (await http.get<ManagedInstance[]>('/api/instances')).data; }
export async function listProvisionHosts() { return (await http.get<ProvisionHost[]>('/api/instance-hosts')).data; }
export async function listProvisionProfiles() { return (await http.get<{id: string;image: string}[]>('/api/instance-profiles')).data; }
export async function storeServiceCredential(username: string,password: string) { return (await http.post<{credentialRef: string}>('/api/instance-credentials',{username,password})).data; }
export async function provisionInstance(request: ProvisionRequest) {return (await http.post<ManagedInstance>('/api/instances',request)).data;}
export async function retireInstance(instance: ManagedInstance) {return (await http.post<ManagedInstance>(`/api/instances/${instance.instanceId}/retire`,{requestId: crypto.randomUUID(),retainVolume: true,expectedState: instance.state})).data;}
export async function setHostBudget(hostId: string,cpu: number,memoryBytes: number,storageBytes: number) {await http.put(`/api/v1/hosts/${hostId}/budget`,{cpu,memoryBytes,storageBytes});}
