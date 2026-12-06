import { http } from './http';
export type RecoveryPurpose = 'INSPECT' | 'CORRECT_CURRENT' | 'RESUME_SERVICE';
export interface RecoveryCatalog {
  available: boolean; message: string; supportedPurposes?: RecoveryPurpose[]; schema?: string; rangeFrom?: string; rangeTo?: string;
  backup?: { jobId: number; label: string; verification: string }; continuity?: boolean;
}
export interface RecoveryPlan {
  purpose: RecoveryPurpose; incidentAt: string; requestId: string; approvalToken?: string;
  backup: { jobId: number; label: string; verification: string }; rangeFrom: string; rangeTo: string;
  continuity: boolean; logFile: string; blockers: string[]; expectations: Record<string, string>;
  backupSource?: { tables: Record<string, number>; rules: Array<{code: string; name: string; query: string}> };
  schema: string; excludedTransactions: string[];
  transactions: Array<{ id: string; requestId: string; kind: string; at: string; tables: string; changes: number; start: number; end: number }>;
}
export interface RecoveryRun {
  id: number; databaseId: number; purpose: RecoveryPurpose; status: string; summary: string;
  candidateId?: string; candidateVersion?: string; createdAt: string; planJson: string;
  results: Array<{ checkKey: string; label: string; expectedValue: string; actualValue: string | null; status: string; message: string }>;
}
const path = (db: number) => `/api/v1/database-instances/${db}/recoveries`;
interface Preparation<T> { preparationId: number; status: string; message?: string; result?: T }
async function awaitPreparation<T>(db: number, initial: Preparation<T>): Promise<T> {
  let work = initial;
  while (work.status === 'PENDING') {
    await new Promise(resolve => setTimeout(resolve, 1500));
    work = (await http.get<Preparation<T>>(`${path(db)}/preparations/${work.preparationId}`)).data;
  }
  if (work.status !== 'SUCCEEDED' || !work.result) throw new Error(work.message ?? 'Agent 작업 실패');
  return work.result;
}
export const getRecoveryCatalog = async (db: number) => awaitPreparation<RecoveryCatalog>(db, (await http.post(`${path(db)}/catalog`)).data);
export const getRecoveries = async (db: number) => (await http.get<RecoveryRun[]>(path(db))).data;
export const getRecovery = async (db: number, id: number) => (await http.get<RecoveryRun>(`${path(db)}/${id}`)).data;
export const previewRecovery = async (db: number, input: object) => awaitPreparation<RecoveryPlan>(db, (await http.post(`${path(db)}/preview`, input)).data);
export const createRecovery = async (db: number, input: object) => (await http.post<RecoveryRun>(path(db), input, { timeout: 120000 })).data;
export const recoveryAction = async (db: number, id: number, action: string) => (await http.post<RecoveryRun>(`${path(db)}/${id}/${action}`, {}, { timeout: 120000 })).data;
