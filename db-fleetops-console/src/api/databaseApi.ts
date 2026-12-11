import { http } from "./http";
import type {
  CreateDatabaseInstanceRequest,
  DatabaseInstanceResponse,
  DatabaseInstanceSummary,
  DefaultDatabaseHealthResponse,
  InventoryHealthCheckResponse,
  BusinessVerificationProfileResponse,
  UpdateDatabaseInstanceRequest,
} from "../types";

/** 데이터베이스 관리 목록에 연결 설정을 등록합니다. 서버를 새로 만들지는 않습니다. */
export async function createDatabaseInstance(
  request: CreateDatabaseInstanceRequest,
): Promise<DatabaseInstanceResponse> {
  const response = await http.post<DatabaseInstanceResponse>(
    "/api/v1/database-instances",
    request,
  );

  return response.data;
}

/** 데이터베이스에 연결할 수 있는 업무 검증 프로필 목록을 조회합니다. */
export async function getBusinessVerificationProfiles(): Promise<BusinessVerificationProfileResponse[]> {
  const response = await http.get<BusinessVerificationProfileResponse[]>(
    "/api/v1/business-verification-profiles",
  );
  return response.data;
}

/** 데이터베이스에 업무 검증 프로필을 연결합니다. null을 전달하면 연결을 해제합니다. */
export async function connectBusinessVerificationProfile(
  databaseId: number,
  profileKey: string | null,
): Promise<DatabaseInstanceResponse> {
  const response = await http.put<DatabaseInstanceResponse>(
    `/api/v1/database-instances/${databaseId}/business-verification-profile`,
    { profileKey },
  );
  return response.data;
}

/** 콘솔에 표시할 데이터베이스 관리 목록의 요약 정보를 조회합니다. */
export async function getDatabaseInstances(): Promise<DatabaseInstanceSummary[]> {
  const response = await http.get<DatabaseInstanceSummary[]>(
    "/api/v1/database-instances",
  );

  return response.data;
}

/** 등록된 데이터베이스 한 개의 정보와 관리 설정을 조회합니다. */
export async function getDatabaseInstance(
  databaseId: number,
): Promise<DatabaseInstanceResponse> {
  const response = await http.get<DatabaseInstanceResponse>(
    `/api/v1/database-instances/${databaseId}`,
  );

  return response.data;
}

/** 등록된 데이터베이스의 관리 정보나 연결 설정을 전달받은 값으로 부분 수정합니다. */
export async function updateDatabaseInstance(
  databaseId: number,
  request: UpdateDatabaseInstanceRequest,
): Promise<DatabaseInstanceResponse> {
  const response = await http.patch<DatabaseInstanceResponse>(
    `/api/v1/database-instances/${databaseId}`,
    request,
  );

  return response.data;
}

/** 관리 목록의 항목을 비활성화합니다. 데이터베이스 서버를 중지하거나 삭제하지 않습니다. */
export async function deactivateDatabaseInstance(
  databaseId: number,
): Promise<void> {
  await http.delete(`/api/v1/database-instances/${databaseId}`);
}

/** 설정된 기본 데이터베이스의 상태를 점검하고 응답을 반환합니다. */
export async function getDefaultDatabaseHealth(): Promise<DefaultDatabaseHealthResponse> {
  const response = await http.get<DefaultDatabaseHealthResponse>(
    "/api/v1/databases/default/health",
  );

  return response.data;
}

/** 등록된 데이터베이스의 상태를 점검하고 관측 결과를 반환합니다. */
export async function runDatabaseHealthCheck(
  databaseId: number,
): Promise<InventoryHealthCheckResponse> {
  const response = await http.post<InventoryHealthCheckResponse>(
    `/api/v1/database-instances/${databaseId}/health-checks`,
  );

  return response.data;
}
