import { http } from './http';
export type RecoveryPurpose = 'INSPECT' | 'CORRECT_CURRENT' | 'RESUME_SERVICE';
export interface RecoveryCatalog {
  available: boolean;
  message: string;
  supportedPurposes?: RecoveryPurpose[];
  schema?: string;
  rangeFrom?: string;
  rangeTo?: string;
  backup?: {
    jobId: number;
    label: string;
    verification: string;
  };
  continuity?: boolean;
}
export interface RecoveryPlan {
  purpose: RecoveryPurpose;
  incidentAt: string;
  requestId: string;
  approvalToken?: string;
  backup: {
    jobId: number;
    label: string;
    verification: string;
  };
  rangeFrom: string;
  rangeTo: string;
  continuity: boolean;
  logFile: string;
  blockers: string[];
  expectations: Record<string, string>;
  backupSource?: {
    tables: Record<string, number>;
    rules: Array<{
      code: string;
      name: string;
      query: string;
    }>;
  };
  schema: string;
  excludedTransactions: string[];
  transactions: Array<{
    id: string;
    requestId: string;
    kind: string;
    at: string;
    tables: string;
    changes: number;
    start: number;
    end: number;
  }>;
}
export interface RecoveryRun {
  artifactsReleased?: boolean;
  id: number;
  databaseId: number;
  purpose: RecoveryPurpose;
  status: string;
  summary: string;
  candidateId?: string;
  candidateVersion?: string;
  approvedAt?: string;
  approvalExpiresAt?: string;
  createdAt: string;
  planJson: string;
  results: Array<{
    checkKey: string;
    label: string;
    expectedValue: string;
    actualValue: string | null;
    status: string;
    message: string;
  }>;
}
export interface RecoveryPlanRequest {
  purpose: RecoveryPurpose;
  /** ISO 8601 형식의 복구 목표 UTC 시각입니다. */
  incidentAt: string;
  requestId: string;
  excludedTransactions: string[];
  approvalToken?: string;
}
export type RecoveryAction = 'execute' | 'retry' | 'reverify' | 'approve' | 'release-artifacts';
export async function switchRecovery(databaseId: number, runId: number, request: {
  requestId: string; excludedData: boolean; reprocessing: boolean;
}): Promise<{ jobId: number; clusterId: string; state: string }> {
  return (await http.post(`${recoveryPath(databaseId)}/${runId}/switch`, request)).data;
}
export interface PreparationOptions {
  signal?: AbortSignal;
  /** 시작 POST 요청과 모든 상태 조회를 포함한 클라이언트의 총 대기 시간입니다. 단위는 밀리초입니다. */
  timeoutMs?: number;
}
const PREPARATION_POLL_INTERVAL_MS = 1500;
const PREPARATION_TIMEOUT_MS = 120000;
const RECOVERY_ACTION_TIMEOUT_MS = 120000;
const recoveryPath = (databaseId: number) => `/api/v1/database-instances/${databaseId}/recoveries`;
interface Preparation<T> {
  preparationId: number;
  status: string;
  message?: string;
  result?: T;
}
function waitForPoll(signal: AbortSignal): Promise<void> {
  signal.throwIfAborted();
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      signal.removeEventListener('abort', cancel);
      resolve();
    }, PREPARATION_POLL_INTERVAL_MS);
    function cancel() {
      clearTimeout(timer);
      signal.removeEventListener('abort', cancel);
      reject(signal.reason);
    }
    signal.addEventListener('abort', cancel, { once: true });
  });
}
async function prepare<T>(databaseId: number, endpoint: 'catalog' | 'preview', input: RecoveryPlanRequest | undefined, options: PreparationOptions): Promise<T> {
  const timeoutMs = options.timeoutMs ?? PREPARATION_TIMEOUT_MS;
  if (!Number.isFinite(timeoutMs) || timeoutMs <= 0)
    throw new RangeError('timeoutMs must be positive and finite');
  options.signal?.throwIfAborted();
  const controller = new AbortController();
  const cancel = () => controller.abort(options.signal?.reason);
  options.signal?.addEventListener('abort', cancel, { once: true });
  const deadline = setTimeout(() => controller.abort(new Error('복구 준비 대기 시간 초과')), timeoutMs);
  const config = { signal: controller.signal, timeout: timeoutMs };
  try {
    let preparation = (await http.post<Preparation<T>>(`${recoveryPath(databaseId)}/${endpoint}`, input, config)).data;
    controller.signal.throwIfAborted();
    while (preparation.status === 'PENDING') {
      await waitForPoll(controller.signal);
      controller.signal.throwIfAborted();
      preparation = (await http.get<Preparation<T>>(`${recoveryPath(databaseId)}/preparations/${preparation.preparationId}`, config)).data;
      controller.signal.throwIfAborted();
    }
    if (preparation.status !== 'SUCCEEDED' || preparation.result == null) {
      throw new Error(preparation.message ?? 'Agent 작업 실패');
    }
    return preparation.result;
  }
  catch (error) {
    if (controller.signal.aborted)
      throw controller.signal.reason;
    throw error;
  }
  finally {
    clearTimeout(deadline);
    options.signal?.removeEventListener('abort', cancel);
  }
}
/** 에이전트를 통한 복구 목록 준비를 시작하고 결과를 주기적으로 조회합니다. 기본 최대 대기 시간은 2분입니다.
* 취소하면 클라이언트 요청과 주기적 조회를 중단합니다. 서버에 이미 등록된 작업은 계속될 수 있습니다.
*/
export function startRecoveryCatalogPreparation(databaseId: number, options: PreparationOptions = {}): Promise<RecoveryCatalog> {
  return prepare(databaseId, 'catalog', undefined, options);
}
/** 진행 중인 복구가 끝날 때까지 기다리지 않고 저장된 복구 실행 목록을 조회합니다. */
export async function getRecoveries(databaseId: number): Promise<RecoveryRun[]> {
  return (await http.get<RecoveryRun[]>(recoveryPath(databaseId))).data;
}
/** 복구 실행에 저장된 현재 상태를 조회합니다. 실제 작업은 아직 진행 중일 수 있습니다. */
export async function getRecovery(databaseId: number, runId: number, signal?: AbortSignal): Promise<RecoveryRun> {
  return (await http.get<RecoveryRun>(`${recoveryPath(databaseId)}/${runId}`, { signal })).data;
}
/** 에이전트의 복구 계획 준비 작업을 등록하고 결과를 기다립니다. 기본 총 대기 제한은 2분입니다.
* 취소하면 클라이언트의 대기만 중단하며, 서버에 이미 등록된 준비 작업은 취소하지 않습니다.
*/
export function previewRecovery(databaseId: number, input: RecoveryPlanRequest, options: PreparationOptions = {}): Promise<RecoveryPlan> {
  return prepare(databaseId, 'preview', input, options);
}
/** 승인 토큰을 사용해 복구 계획을 저장합니다. 복원 작업을 시작하지는 않습니다. */
export async function createRecovery(databaseId: number, input: RecoveryPlanRequest, signal?: AbortSignal): Promise<RecoveryRun> {
  return (await http.post<RecoveryRun>(recoveryPath(databaseId), input, { timeout: RECOVERY_ACTION_TIMEOUT_MS, signal })).data;
}
/** 실행, 새 인스턴스에서의 재시도, 검증 또는 승인을 요청하고 갱신된 복구 실행을 반환합니다.
* 요청이 끝난 뒤에도 에이전트 작업은 계속될 수 있습니다. 클라이언트의 취소로 요청한 동작이 되돌려지지는 않습니다.
*/
export async function recoveryAction(databaseId: number, runId: number, action: RecoveryAction, signal?: AbortSignal): Promise<RecoveryRun> {
  return (await http.post<RecoveryRun>(`${recoveryPath(databaseId)}/${runId}/${action}`, {}, { timeout: RECOVERY_ACTION_TIMEOUT_MS, signal })).data;
}
