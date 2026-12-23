import { http } from './http';

export interface ProtectionPolicyInput {
  enabled: boolean;
  intervalSeconds: number;
  retentionDays: number;
}

export interface ProtectionPolicy extends ProtectionPolicyInput {
  lastJobId: number | null;
}

export interface ProtectionArtifact {
  id: number;
  sourceUuid: string;
  scope: string;
  version: string;
  state: string;
  confirmedAt: string | null;
  receivedFile: string | null;
  receivedPosition: number;
  confirmedFile: string | null;
  confirmedPosition: number;
  pinned: boolean;
  deletionCandidate: boolean;
  reason: string | null;
  referenceOwners: string[];
  retireJobId: number | null;
  createdAt: string;
}

function protectionPath(databaseId: number): string {
  return `/api/databases/${databaseId}/protection`;
}

/** DB의 보호 정책을 조회하며, 미설정 정책은 null로 반환한다. */
export async function getProtectionPolicy(databaseId: number): Promise<ProtectionPolicy | null> {
  return (await http.get<ProtectionPolicy | null>(`${protectionPath(databaseId)}/policy`)).data;
}

/** 지정한 오프셋부터 서버 페이지 크기에 맞춰 보호 산출물을 조회한다. */
export async function listProtectionArtifacts(databaseId: number, offset: number): Promise<ProtectionArtifact[]> {
  return (await http.get<ProtectionArtifact[]>(`${protectionPath(databaseId)}/artifacts?offset=${offset}`)).data;
}

/** 보호 정책을 저장하고 최근 정책 작업 식별자를 포함한 결과를 반환한다. */
export async function saveProtectionPolicy(databaseId: number, policy: ProtectionPolicyInput): Promise<ProtectionPolicy> {
  return (await http.put<ProtectionPolicy>(`${protectionPath(databaseId)}/policy`, policy)).data;
}

/** run/preparation 참조만 해제하며, 알 수 없는 소유자 형식은 요청하지 않는다. */
export async function releaseProtectionReference(databaseId: number, owner: string): Promise<void> {
  if (!/^(run|preparation)-[0-9]+$/.test(owner)) return;

  const [ownerKind, ownerId] = owner.split('-');
  const recoveryPath = ownerKind === 'preparation' ? `preparations/${ownerId}` : ownerId;
  await http.post(`/api/v1/database-instances/${databaseId}/recoveries/${recoveryPath}/release-artifacts`);
}

/** 새 요청 식별자로 백업과 연결된 로그의 정리를 요청한다. 실제 정리 여부는 서버가 판단한다. */
export async function retireProtectionArtifact(databaseId: number, artifactId: number): Promise<void> {
  await http.post(`${protectionPath(databaseId)}/artifacts/${artifactId}/retire`, {
    requestId: crypto.randomUUID(),
  });
}
