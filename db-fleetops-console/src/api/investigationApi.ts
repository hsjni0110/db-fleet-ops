import { http } from './http';
import type { Observation, Evidence, RequestTrace } from '../types/investigation';
const base = (db: number) => `/api/v1/database-instances/${db}/investigations`;
export const captureObservation = async (db: number) => (await http.post<Observation>(base(db), null, { timeout: 45000 })).data;
export const loadObservation = async (db: number, id: number) => (await http.get<Observation>(`${base(db)}/${id}`)).data;
export const searchObservations = async (db: number, from: string, to: string) => (await http.get<Observation[]>(base(db), { params: { from, to } })).data;
export const loadPlans = async (db: number, id: number, execution: string) => (await http.get<Evidence[]>(`${base(db)}/${id}/plans`, { params: { execution } })).data;
export const explainExecution = async (db: number, id: number, execution: string, estimate: boolean) => (await http.post<Evidence>(`${base(db)}/${id}/plans`, null, { params: { execution, estimate }, timeout: 20000 })).data;
export const inspectIndexes = async (db: number, id: number, execution: string, schema: string, table: string) => (await http.post<Evidence>(`${base(db)}/${id}/indexes`, null, { params: { execution, schema, table } })).data;
export const loadRequestTraces = async (db: number, id: number, thread: number, session: number, execution?: string, transaction?: string) => (await http.get<RequestTrace[]>(`${base(db)}/${id}/request-traces`, { params: { thread, session, execution, transaction } })).data;

export const loadSavedIndexes = async (db: number, id: number, execution: string) => (await http.get<Evidence[]>(`${base(db)}/${id}/indexes`, { params: { execution } })).data;

export const matchRequestExecutions = async (db: number, id: number, request: string) => (await http.get<string[]>(`${base(db)}/${id}/request-matches`, { params: { request } })).data;
