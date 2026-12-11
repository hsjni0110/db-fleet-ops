import { http } from "./http";
import type {
  BackupJobRequest,
  OperationJobResponse,
} from "../types";

export interface BackupBinlogPosition {
  file: string;
  position: number;
}

/** 백업 작업에 저장된 binlog 파일과 바이트 위치를 조회합니다. HTTP 204 응답이면 null을 반환합니다. */
export async function getBackupBinlogPosition(jobId: string): Promise<BackupBinlogPosition | null> {
  const response = await http.get<BackupBinlogPosition>(`/api/v1/jobs/${jobId}/backup-binlog-position`);
  return response.status === 204 ? null : response.data;
}

/** 운영 작업 목록과 저장된 현재 상태를 조회합니다. */
export async function getOperationJobs(): Promise<OperationJobResponse[]> {
  const response = await http.get<OperationJobResponse[]>("/api/v1/jobs");

  return response.data;
}

/** 실행 완료를 기다리지 않고 식별자로 작업을 조회합니다. */
export async function getOperationJob(
  jobId: number | string,
): Promise<OperationJobResponse> {
  const response = await http.get<OperationJobResponse>(`/api/v1/jobs/${jobId}`);

  return response.data;
}

/** 백업 작업을 등록하고 에이전트 실행이 완료되기 전에 작업 정보를 반환합니다.
 * 같은 요청을 재시도할 때는 선택적으로 지정한 멱등성 키를 재사용합니다. */
export async function createBackupJob(
  databaseId: number,
  request: BackupJobRequest,
  idempotencyKey?: string,
): Promise<OperationJobResponse> {
  const response = await http.post<OperationJobResponse>(
    `/api/v1/database-instances/${databaseId}/operations/backups`,
    request,
    {
      headers: idempotencyKey
        ? {
            "Idempotency-Key": idempotencyKey,
          }
        : undefined,
    },
  );

  return response.data;
}
