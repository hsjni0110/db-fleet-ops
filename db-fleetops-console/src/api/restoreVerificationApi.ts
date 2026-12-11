import { http } from "./http";
import type { RestoreVerificationResponse } from "../types";

/** 백업 작업에 연결된 복원 검증 기록을 조회합니다. */
export async function getRestoreVerificationByJobId(
  jobId: number,
): Promise<RestoreVerificationResponse> {
  const response = await http.get<RestoreVerificationResponse>(
    `/api/v1/jobs/${jobId}/restore-verification`,
  );

  return response.data;
}

/** 데이터베이스의 최신 저장된 복원 검증을 조회합니다. 새 검증을 시작하지 않습니다. */
export async function getLatestRestoreVerificationByDatabaseId(
  databaseId: number,
): Promise<RestoreVerificationResponse> {
  const response = await http.get<RestoreVerificationResponse>(
    `/api/v1/databases/${databaseId}/restore-verifications/latest`,
  );

  return response.data;
}

/** 식별자로 복원 검증 기록과 검사 결과를 조회합니다. */
export async function getRestoreVerification(
  verificationId: number,
): Promise<RestoreVerificationResponse> {
  const response = await http.get<RestoreVerificationResponse>(
    `/api/v1/restore-verifications/${verificationId}`,
  );

  return response.data;
}
