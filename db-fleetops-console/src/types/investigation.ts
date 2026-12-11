/** SQL 열의 단일 값 타입입니다. 열 이름은 진단 쿼리에 따라 달라집니다. */
export type DiagnosticValue = string | number | boolean | null;
export interface DiagnosticRow {
  [column: string]: DiagnosticValue | DiagnosticRow[] | undefined;
  threadId?: number | null;
  eventId?: number | null;
  endEventId?: number | null;
  sessionId?: number | null;
  timerStart?: number | null;
  timerEnd?: number | null;
  timerNow?: number | null;
  seconds?: number | null;
  rowsExamined?: number | null;
  rowsAffected?: number | null;
  rowsSent?: number | null;
  mysqlError?: number | null;
  waitingThreadId?: number | null;
  waitingEventId?: number | null;
  blockingThreadId?: number | null;
  blockingSessionId?: number | null;
  waitingSessionId?: number | null;
  sqlText?: string | null;
  tableName?: string | null;
  schemaName?: string | null;
  digest?: string | null;
  serverUuid?: string | null;
  bootAt?: string | null;
  wallTime?: string | null;
  type?: string | null;
  table?: string | null;
  key?: string | null;
}
/** 관측 정보와 수집한 잠금 근거를 함께 담은 SQL 실행입니다. */
export interface ExecutionRow extends DiagnosticRow {
  source: string;
  observationId: number;
  observedAt: string;
  executionStart?: string;
  identity: string;
  lockRows: DiagnosticRow[];
  samples?: ExecutionRow[];
  observedLock?: boolean;
}
export interface Evidence {
  question: string;
  status: string;
  message: string;
  observedAt: string;
  sql: string;
  parameters: unknown[];
  rows: DiagnosticRow[];
}
export interface Observation {
  id: number;
  databaseId: number;
  observedAt: string;
  evidence: Record<string, Evidence>;
}
export interface RequestTrace {
  requestId: string;
  traceId: string;
  serverUuid: string;
  threadId: number;
  sessionId: number;
  connectionAcquiredAt: string;
  connectionReleasedAt: string;
  spans: {
    name: string;
    startedAt: string;
    endedAt: string;
    detail: string;
  }[];
}
