export interface SqlTarget {
  databaseId: number;
  name: string;
  databaseName: string;
  instanceId: string;
  hostId: string;
  serverUuid: string;
  role: string;
  serviceUsername: string;
}
export interface SqlResult {
  executionStarted?: boolean;
  columns?: { name: string; type: string }[];
  rows?: (string | null)[][];
  affectedRows?: string | null;
  lastInsertId?: string | null;
  elapsedMillis?: number;
  truncated?: boolean;
  errorCode?: string;
  errorMessage?: string;
  serviceGrants?: string[];
  haCompatible?: boolean;
}
export interface SqlExecution {
  instanceId: string;
  serverUuid: string;
  id: string;
  databaseId: number;
  state: string;
  createdAt: string;
  deadline: string;
  runtimeStopped: boolean;
  result: SqlResult;
}
