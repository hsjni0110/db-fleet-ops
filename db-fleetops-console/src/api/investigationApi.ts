import { http } from './http';
import type { Observation, Evidence, RequestTrace } from '../types/investigation';
const CAPTURE_TIMEOUT_MS = 45000;
const EXPLAIN_TIMEOUT_MS = 20000;

const investigationPath = (databaseId: number) => `/api/v1/database-instances/${databaseId}/investigations`;
/** 새 진단 스냅샷을 수집해 저장합니다. 개별 진단 근거에는 일부 수집 또는 수집 불가 상태가 포함될 수 있습니다. */
export async function captureObservation(databaseId: number) {
  return (await http.post<Observation>(investigationPath(databaseId), null, { timeout: CAPTURE_TIMEOUT_MS })).data;
}

/** 데이터베이스에서 새 근거를 수집하지 않고 저장된 진단 스냅샷을 조회합니다. */
export async function loadObservation(databaseId: number, observationId: number) {
  return (await http.get<Observation>(`${investigationPath(databaseId)}/${observationId}`)).data;
}

/** ISO 8601 형식의 시작·종료 시각을 포함한 구간에서 저장된 스냅샷을 최신순으로 최대 200개 조회합니다. 서버는 조회 범위를 7일로 제한합니다. */
export async function searchObservations(databaseId: number, from: string, to: string) {
  return (await http.get<Observation[]>(investigationPath(databaseId), { params: { from, to } })).data;
}

/** 해당 관측의 thread:event 실행 키에 저장된 실행계획 근거를 조회합니다. */
export async function loadPlans(databaseId: number, observationId: number, execution: string) {
  return (await http.get<Evidence[]>(`${investigationPath(databaseId)}/${observationId}/plans`, { params: { execution } })).data;
}

/** thread:event 실행 키의 실행계획 근거를 수집하고 결과를 저장합니다.
 * estimate=true이면 EXPLAIN으로 저장된 SQL을 실행하지 않고 예상 계획을 구합니다. 그 외에는 현재 연결을 조사합니다.
 * 실행이 끝났거나 근거를 수집할 수 없으면 반환된 상태에 표시합니다. */
export async function explainExecution(databaseId: number, observationId: number, execution: string, estimate: boolean) {
  return (await http.post<Evidence>(`${investigationPath(databaseId)}/${observationId}/plans`, null, { params: { execution, estimate }, timeout: EXPLAIN_TIMEOUT_MS })).data;
}

/** 선택한 실행의 현재 인덱스 메타데이터를 수집하고 대상을 확인할 수 있으면 근거를 저장합니다.
 * 테이블 별칭을 실제 테이블로 확인할 수 없으면 메타데이터를 추측하지 않고 수집 불가 근거를 반환합니다. */
export async function inspectIndexes(databaseId: number, observationId: number, execution: string, schema: string, table: string) {
  return (await http.post<Evidence>(`${investigationPath(databaseId)}/${observationId}/indexes`, null, { params: { execution, schema, table } })).data;
}

/** 관측, 스레드, 세션에 연관된 저장된 애플리케이션 트레이스를 조회합니다.
 * 선택적인 실행·트랜잭션 식별자로 연관 범위를 좁힙니다. 새 트레이스 수집을 시작하지 않습니다. */
export async function loadRequestTraces(databaseId: number, observationId: number, thread: number, session: number, execution?: string, transaction?: string) {
  return (await http.get<RequestTrace[]>(`${investigationPath(databaseId)}/${observationId}/request-traces`, { params: { thread, session, execution, transaction } })).data;
}

/** 해당 관측의 thread:event 실행 키에 저장된 인덱스 근거를 조회합니다. */
export async function loadSavedIndexes(databaseId: number, observationId: number, execution: string) {
  return (await http.get<Evidence[]>(`${investigationPath(databaseId)}/${observationId}/indexes`, { params: { execution } })).data;
}

/** 전달받은 애플리케이션 요청 식별자에 연관된 해당 관측의 thread:event 키를 반환합니다. */
export async function matchRequestExecutions(databaseId: number, observationId: number, request: string) {
  return (await http.get<string[]>(`${investigationPath(databaseId)}/${observationId}/request-matches`, { params: { request } })).data;
}
