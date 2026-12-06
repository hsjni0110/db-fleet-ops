export type DiagnosticRow = Record<string, any>;
export interface Evidence { question: string; status: string; message: string; observedAt: string; sql: string; parameters: unknown[]; rows: DiagnosticRow[] }
export interface Observation { id: number; databaseId: number; observedAt: string; evidence: Record<string, Evidence> }
export interface RequestTrace { requestId: string; traceId: string; serverUuid: string; threadId: number; sessionId: number; connectionAcquiredAt: string; connectionReleasedAt: string; spans: { name: string; startedAt: string; endedAt: string; detail: string }[] }
