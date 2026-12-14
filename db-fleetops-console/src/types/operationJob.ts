export type OperationJobType =
  | "REPLICA_CREATE"
  | "REPLICA_RETIRE"
  | "INSTANCE_PROVISION"
  | "INSTANCE_RETIRE"
  | "ARTIFACT_RETIRE"
  | "BACKUP"
  | "RECOVERY"
  | "CONFIGURATION_CHECK"
  | "CONFIGURATION_APPLY"
  | "RESTART";

export type OperationJobStatus =
  | "QUEUED"
  | "RUNNING"
  | "SUCCEEDED"
  | "FAILED"
  | "CANCELLED"
  | "TIMED_OUT";

export type OperationTaskType =
  | "MYSQL_REPLICA_CREATE"
  | "MYSQL_REPLICA_RETIRE"
  | "MYSQL_INSTANCE_PROVISION"
  | "MYSQL_INSTANCE_RETIRE"
  | "MYSQL_ARTIFACT_DELETE"
  | "COLLECT_LINUX_STATUS"
  | "MYSQL_LOGICAL_BACKUP"
  | "MYSQL_RESTORE_VERIFY"
  | "MYSQL_RECOVERY_CATALOG"
  | "MYSQL_RECOVERY_PLAN"
  | "MYSQL_RECOVERY_RESTORE"
  | "MYSQL_RECOVERY_REPLAY"
  | "MYSQL_RECOVERY_VERIFY"
  | "CONFIGURATION_CHECK";

export type OperationTaskStatus =
  | "QUEUED"
  | "RUNNING"
  | "SUCCEEDED"
  | "FAILED"
  | "CANCELLED";

export interface OperationJobResponse {
  jobId: number;
  jobType: OperationJobType;
  status: OperationJobStatus;
  targetDatabaseId: number;
  requestedBy: string;
  retryCount: number;
  maxRetryCount: number;
  leaseOwner?: string | null;
  leaseUntil?: string | null;
  availableAt?: string | null;
  startedAt?: string | null;
  finishedAt?: string | null;
  resultCode?: string | null;
  resultMessage?: string | null;
  createdAt: string;
}

export interface BackupJobRequest {
  reason: string;
  requestedBy: string;
}

export interface ConfigurationCheckJobRequest {
  profileId: number;
  requestedBy: string;
  reason: string;
}
