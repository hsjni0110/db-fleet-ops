/** 서버의 비동기 모의 테스트 계약입니다. 생성할 숫자 값은 문자열로 보존합니다. */
export type RuleKind =
  | "DEFAULT"
  | "CONSTANT"
  | "SEQUENCE"
  | "INTEGER"
  | "DECIMAL"
  | "CHOICE"
  | "TEMPLATE"
  | "UUID"
  | "DATE"
  | "NULL";
export interface Rule {
  column: string;
  kind: RuleKind;
  value?: string;
  start?: string;
  step?: string;
  min?: string;
  max?: string;
  values?: string[];
  template?: string;
  nullPercent?: number;
}
export interface Column {
  name: string;
  dataType: string;
  columnType: string;
  nullable: boolean;
  defaultValue: string | null;
  extra: string;
  maxLength: number | null;
  precision: number | null;
  scale: number | null;
}
export interface Schema {
  databaseName: string;
  tableName: string;
  engine: string;
  fingerprint: string;
  columns: Column[];
  indexes: { name: string; unique: boolean; columns: string[] }[];
  foreignKeys: {
    name: string;
    columns: string[];
    referencedSchema: string;
    referencedTable: string;
    referencedColumns: string[];
  }[];
  checks: { name: string; clause: string }[];
  triggers: { name: string; event: string; statement: string }[];
  blockedReasons: string[];
}
export interface Options {
  concurrency: number;
  tps: number;
  durationSeconds: number;
  rowsPerTransaction: number;
  seed: number;
}
export interface Spec {
  operation?: "INSERT" | "SELECT";
  query?: string;
  target?: "WRITE_ENDPOINT" | "READ_ENDPOINT" | "REPLICA";
  replicaInstanceId?: string;
  replicaServerUuid?: string;
  queryTimeoutSeconds?: number;
  databaseName?: string;
  tableName?: string;
  fingerprint?: string;
  rules?: Rule[];
  foreignKeyRules?: { constraint: string; tuples: string[][] }[];
  options?: Options;
}
export interface Result {
  explain?: Record<string, string | null>[];
  explainError?: string;
  completedQueries?: number;
  readRows?: number;
  readBytes?: number;
  actualQps?: number;
  servedBy?: Record<string, number>;
  databases?: string[];
  tables?: { name: string; engine: string }[];
  schema?: Schema;
  sql?: string;
  rows?: Record<string, unknown>[];
  estimatedTransactions?: number;
  estimatedRows?: number;
  blockedReasons?: string[];
  attempted?: number;
  committed?: number;
  failed?: number;
  unknown?: number;
  notStarted?: number;
  insertedRows?: number;
  elapsedSeconds?: number;
  actualTps?: number;
  p50Millis?: number;
  p95Millis?: number;
  p99Millis?: number;
  errors?: Record<string, number>;
  errorSamples?: {
    code: string;
    phase: string;
    requestNumber: number;
    sqlState?: string;
    message?: string;
  }[];
  complete?: boolean;
}
export interface Workload {
  id: string;
  clusterId: string;
  jobId: number;
  kind: "INSPECT" | "PREVIEW" | "RUN";
  state:
    | "QUEUED"
    | "RUNNING"
    | "SUCCEEDED"
    | "STOPPED"
    | "FAILED"
    | "REQUIRES_INSPECTION";
  createdAt: string;
  updatedAt: string;
  deadline: string;
  stopRequested: boolean;
  runtimeStopped: boolean;
  reason: string | null;
  spec: Spec;
  result: Result | null;
}
