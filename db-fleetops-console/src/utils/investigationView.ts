import type { DiagnosticRow, Observation } from '../types/investigation';

export function executionStart(row: DiagnosticRow, observation?: Observation): string | undefined {
  const clock = observation?.evidence.clock?.rows[0];
  if (clock?.timerNow == null || row.timerStart == null) return undefined;
  const value = new Date(clock.wallTime).getTime() + (Number(row.timerStart) - Number(clock.timerNow)) / 1e9;
  return Number.isFinite(value) ? new Date(value).toISOString() : undefined;
}
export const executionKey = (row: DiagnosticRow) => `${row.threadId}:${row.eventId}`;
export function executionIdentity(row: DiagnosticRow, observation: Observation): string {
  // timerStart distinguishes reused thread/event identifiers after a server restart.
  return `${observation.databaseId}:${observation.evidence.identity?.rows[0]?.serverUuid ?? 'unknown'}:${executionKey(row)}:${row.timerStart ?? observation.id}`;
}
export function locksFor(row: DiagnosticRow, observation?: Observation): DiagnosticRow[] {
  return (observation?.evidence.locks?.rows ?? []).filter(lock =>
    String(lock.waitingThreadId) === String(row.threadId) && Number(lock.waitingEventId) >= Number(row.eventId)
    && (row.endEventId == null || Number(lock.waitingEventId) <= Number(row.endEventId)));
}
export function snapshotExecutions(observation?: Observation): DiagnosticRow[] {
  if (!observation) return [];
  const result = new Map<string, DiagnosticRow>();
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
export function aggregateExecutions(observations: Observation[], from?: number, to?: number): DiagnosticRow[] {
  const grouped = new Map<string, DiagnosticRow[]>();
  for (const observation of observations) for (const row of snapshotExecutions(observation)) {
    const start = row.executionStart ? new Date(row.executionStart).getTime() : undefined;
    const end = start == null ? undefined : start + Number(row.seconds ?? 0) * 1000;
    if (start != null && end != null && ((to != null && start > to) || (from != null && end < from))) continue;
    const samples = grouped.get(row.identity) ?? [];
    samples.push(row); grouped.set(row.identity, samples);
  }
  return [...grouped.values()].map<DiagnosticRow>(samples => {
    samples.sort((a, b) => String(b.observedAt).localeCompare(String(a.observedAt)));
    // Completed statistics are authoritative, even if an older snapshot contains Lock Wait.
    const representative = [...samples].reverse().find(row => row.endEventId != null && row.sessionId != null)
      ?? samples.find(row => row.endEventId != null) ?? samples.find(row => row.sessionId != null) ?? samples[0]!;
    return { ...representative, samples, observedLock: samples.some(row => row.lockRows.length > 0) };
  }).sort((a, b) => Number(b.seconds ?? 0) - Number(a.seconds ?? 0));
}
export function isDiagnosticSql(sql: unknown): boolean {
  const text = String(sql ?? '').replace(/\/\*[\s\S]*?\*\//g, '').replace(/--[^\n]*/g, '').trim();
  return /^(EXPLAIN|SHOW|DESCRIBE|DESC)\b/i.test(text)
    || /\b(performance_schema|information_schema|sys)\s*\./i.test(text)
    || /^SELECT\s+(?:@@|CONNECTION_ID\s*\()/i.test(text);
}
export function scanFinding(row?: DiagnosticRow, plan?: { rows: DiagnosticRow[]; status: string }): string {
  if (plan?.status === 'OK') {
    const full = plan.rows.find(step => ['ALL', 'index'].includes(step.type));
    if (full) return `${full.type === 'ALL' ? '테이블 전체 스캔' : '인덱스 전체 스캔'} / ${full.table ?? '테이블 미수집'}`;
    const indexed = plan.rows.find(step => step.key);
    if (indexed) return `인덱스 접근 / ${indexed.key}`;
  }
  if (/^\s*(UPDATE|DELETE)\b/i.test(String(row?.sqlText ?? '')) && row?.rowsExamined != null && row?.rowsAffected != null && Number(row.rowsExamined) >= 1000 && Number(row.rowsExamined) >= Math.max(Number(row.rowsAffected), 1) * 100)
    return '과다 스캔 의심 / 실행계획 확인 필요';
  return '실행계획 분석 전';
}
