import type { DiagnosticRow, ExecutionRow, Observation } from '../types/investigation';

const BOOT_ESTIMATE_TOLERANCE_MS = 2000;
const PICOS_PER_MILLISECOND = 1e9;
const MINIMUM_SCAN_ROWS = 1000;
const EXAMINED_TO_AFFECTED_RATIO = 100;

/** 수집한 실제 시각과 피코초 타이머 값으로 실행 시작 시각을 UTC 기준으로 추정합니다. */
export function executionStart(row: DiagnosticRow, observation?: Observation): string | undefined {
  const clock = observation?.evidence.clock?.rows[0];
  if (clock?.timerNow == null || row.timerStart == null) return undefined;
  const startMilliseconds = new Date(clock.wallTime ?? '').getTime() + (Number(row.timerStart) - Number(clock.timerNow)) / PICOS_PER_MILLISECOND;
  return Number.isFinite(startMilliseconds) ? new Date(startMilliseconds).toISOString() : undefined;
}
/** 관측별 진단 API에서 사용하는 스레드·이벤트 키를 반환합니다. */
export const executionKey = (row: DiagnosticRow) => `${row.threadId}:${row.eventId}`;

/** 서버 기동 근거로 표본을 식별합니다. 식별 정보가 부족하면 해당 관측 안에서만 식별합니다. */
export function executionIdentity(row: DiagnosticRow, observation: Observation): string {
  const server = observation.evidence.identity?.rows[0];
  const bootAt = Date.parse(server?.bootAt ?? '');
  const complete = server?.serverUuid && Number.isFinite(bootAt)
    && row.threadId != null && row.eventId != null && row.timerStart != null;
  const scope = complete ? `${server.serverUuid}:${bootAt}` : `observation:${observation.id}`;
  return `${observation.databaseId}:${scope}:${executionKey(row)}:${row.timerStart ?? 'unknown'}`;
}

/** 실행의 이벤트 구간에 속하는 잠금 대기를 선택합니다. */
export function locksFor(row: DiagnosticRow, observation?: Observation): DiagnosticRow[] {
  return (observation?.evidence.locks?.rows ?? []).filter(lock =>
    String(lock.waitingThreadId) === String(row.threadId) && Number(lock.waitingEventId) >= Number(row.eventId)
    && (row.endEventId == null || Number(lock.waitingEventId) <= Number(row.endEventId)));
}
/** 한 스냅샷의 수집 결과를 합칩니다. 중복된 실행은 이력보다 현재 실행 정보를 우선합니다. */
export function snapshotExecutions(observation?: Observation): ExecutionRow[] {
  if (!observation) return [];
  const result = new Map<string, ExecutionRow>();
  for (const source of ['current', 'history', 'history_long']) {
    for (const row of observation.evidence[source]?.rows ?? []) {
      if (!result.has(executionKey(row))) result.set(executionKey(row), {
        ...row, source, observationId: observation.id, observedAt: observation.observedAt,
        executionStart: executionStart(row, observation), identity: executionIdentity(row, observation),
        lockRows: locksFor(row, observation),
      });
    }
  }
  return [...result.values()];
}
/** 같은 서버 기동 이후의 표본을 합치면서 잠금 근거와 완료된 실행 통계를 보존합니다.
 * `from`과 `to`는 양 끝을 포함하는 Unix 밀리초 시각입니다. 시작 시각이 없는 표본도 표시합니다.
 * 기동 시각 추정값의 오차는 2초까지 허용합니다. 식별 정보가 없으면 서로 다른 스냅샷의 표본을 합치지 않습니다.
 */
export function aggregateExecutions(observations: Observation[], from?: number, to?: number): ExecutionRow[] {
  const grouped = new Map<string, ExecutionRow[]>();
  const bootGroups: Array<{ databaseId: number; uuid: string; bootAt: number }> = [];
  const bootScope = new Map<number, number>();
  for (const observation of [...observations].sort((a, b) => a.id - b.id)) {
    const server = observation.evidence.identity?.rows[0];
    const bootAt = Date.parse(server?.bootAt ?? '');
    if (!server?.serverUuid || !Number.isFinite(bootAt)) continue;
    let group = bootGroups.find(item => item.databaseId === observation.databaseId
      && item.uuid === server.serverUuid && Math.abs(item.bootAt - bootAt) <= BOOT_ESTIMATE_TOLERANCE_MS);
    if (!group) {
      group = { databaseId: observation.databaseId, uuid: server.serverUuid, bootAt };
      bootGroups.push(group);
    }
    bootScope.set(observation.id, group.bootAt);
  }
  for (const observation of observations) {
    for (const row of snapshotExecutions(observation)) {
      const start = row.executionStart ? new Date(row.executionStart).getTime() : undefined;
      const end = start == null ? undefined : start + Number(row.seconds ?? 0) * 1000;
      if (start != null && end != null && ((to != null && start > to) || (from != null && end < from))) continue;
      const bootAt = bootScope.get(observation.id);
      const groupKey = bootAt != null && row.threadId != null && row.eventId != null && row.timerStart != null
        ? `${observation.databaseId}:${observation.evidence.identity?.rows[0]?.serverUuid}:${bootAt}:${executionKey(row)}:${row.timerStart}`
        : row.identity;
      const samples = grouped.get(groupKey) ?? [];
      samples.push(row);
      grouped.set(groupKey, samples);
    }
  }
  return [...grouped.values()].map<ExecutionRow>(samples => {
    samples.sort((a, b) => String(b.observedAt).localeCompare(String(a.observedAt)));
    // 이전 스냅샷에 잠금 대기가 있더라도 완료된 실행 통계를 우선합니다.
    const representative = [...samples].reverse().find(row => row.endEventId != null && row.sessionId != null)
      ?? samples.find(row => row.endEventId != null) ?? samples.find(row => row.sessionId != null) ?? samples[0]!;
    return { ...representative, samples, observedLock: samples.some(row => row.lockRows.length > 0) };
  }).sort((a, b) => Number(b.seconds ?? 0) - Number(a.seconds ?? 0));
}
/** 진단 SQL 표시 필터에 사용할 계측·메타데이터 SQL을 판별합니다. */
export function isDiagnosticSql(sql: unknown): boolean {
  const text = String(sql ?? '').replace(/\/\*[\s\S]*?\*\//g, '').replace(/--[^\n]*/g, '').trim();
  return /^(EXPLAIN|SHOW|DESCRIBE|DESC)\b/i.test(text)
    || /\b(performance_schema|information_schema|sys)\s*\./i.test(text)
    || /^SELECT\s+(?:@@|CONNECTION_ID\s*\()/i.test(text);
}
/** 실행계획이 있으면 접근 방식을 설명하고, 없으면 UPDATE/DELETE의 과도한 스캔 여부를 표시합니다. */
export function scanFinding(row?: DiagnosticRow, plan?: { rows: DiagnosticRow[]; status: string }): string {
  if (plan?.status === 'OK') {
    const full = plan.rows.find(step => ['ALL', 'index'].includes(step.type ?? ''));
    if (full) return `${full.type === 'ALL' ? '테이블 전체 스캔' : '인덱스 전체 스캔'} / ${full.table ?? '테이블 미수집'}`;
    const indexed = plan.rows.find(step => step.key);
    if (indexed) return `인덱스 접근 / ${indexed.key}`;
  }
  const isMutation = /^\s*(UPDATE|DELETE)\b/i.test(String(row?.sqlText ?? ''));
  if (isMutation && row?.rowsExamined != null && row.rowsAffected != null
    && Number(row.rowsExamined) >= MINIMUM_SCAN_ROWS
    && Number(row.rowsExamined) >= Math.max(Number(row.rowsAffected), 1) * EXAMINED_TO_AFFECTED_RATIO) {
    return '과다 스캔 의심 / 실행계획 확인 필요';
  }
  return '실행계획 분석 전';
}
