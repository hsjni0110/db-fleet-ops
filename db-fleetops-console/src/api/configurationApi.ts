import { http } from "./http";
import type {
  AddConfigurationProfileParameterRequest,
  ConfigurationApplyResponse,
  ConfigurationDriftResponse,
  ConfigurationProfileParameterResponse,
  ConfigurationProfileResponse,
  CreateConfigurationApplyJobRequest,
  CreateConfigurationApplyJobResponse,
  CreateConfigurationCheckJobRequest,
  CreateConfigurationProfileRequest,
  DatabaseEngine,
  OperationJobResponse,
} from "../types";

/** 재사용할 수 있는 설정 프로필을 만듭니다. 데이터베이스에 파라미터를 적용하지는 않습니다. */
export async function createConfigurationProfile(
  request: CreateConfigurationProfileRequest,
): Promise<ConfigurationProfileResponse> {
  const response = await http.post<ConfigurationProfileResponse>(
    "/api/v1/configuration-profiles",
    request,
  );

  return response.data;
}

/** 설정 프로필 목록을 조회합니다. 데이터베이스 엔진을 지정하면 해당 엔진으로 범위를 제한합니다. */
export async function getConfigurationProfiles(
  engineType?: DatabaseEngine,
): Promise<ConfigurationProfileResponse[]> {
  const response = await http.get<ConfigurationProfileResponse[]>(
    "/api/v1/configuration-profiles",
    {
      params: {
        engineType,
      },
    },
  );

  return response.data;
}

/** 저장된 식별자로 프로필 메타데이터를 조회합니다. */
export async function getConfigurationProfile(
  profileId: number,
): Promise<ConfigurationProfileResponse> {
  const response = await http.get<ConfigurationProfileResponse>(
    `/api/v1/configuration-profiles/${profileId}`,
  );

  return response.data;
}

/** 설정 작업에서 사용할 수 있도록 설정 프로필을 활성화합니다. */
export async function activateConfigurationProfile(
  profileId: number,
): Promise<ConfigurationProfileResponse> {
  const response = await http.post<ConfigurationProfileResponse>(
    `/api/v1/configuration-profiles/${profileId}/activate`,
  );

  return response.data;
}

/** 저장된 파라미터를 삭제하지 않고 설정 프로필을 비활성화합니다. */
export async function deactivateConfigurationProfile(
  profileId: number,
): Promise<ConfigurationProfileResponse> {
  const response = await http.post<ConfigurationProfileResponse>(
    `/api/v1/configuration-profiles/${profileId}/deactivate`,
  );

  return response.data;
}

/** 저장된 설정 프로필에 파라미터 목표값을 추가합니다. */
export async function addConfigurationProfileParameter(
  profileId: number,
  request: AddConfigurationProfileParameterRequest,
): Promise<ConfigurationProfileParameterResponse> {
  const response = await http.post<ConfigurationProfileParameterResponse>(
    `/api/v1/configuration-profiles/${profileId}/parameters`,
    request,
  );

  return response.data;
}

/** 설정 프로필에 저장된 파라미터 목표값을 조회합니다. */
export async function getConfigurationProfileParameters(
  profileId: number,
): Promise<ConfigurationProfileParameterResponse[]> {
  const response = await http.get<ConfigurationProfileParameterResponse[]>(
    `/api/v1/configuration-profiles/${profileId}/parameters`,
  );

  return response.data;
}

/** 설정 차이 점검 작업을 등록하고 점검 완료 전에 작업 정보를 반환합니다.
 * 같은 작업 등록을 재시도할 때는 선택적으로 지정한 멱등성 키를 재사용합니다. */
export async function createConfigurationCheckJob(
  databaseId: number,
  request: CreateConfigurationCheckJobRequest,
  idempotencyKey?: string,
): Promise<OperationJobResponse> {
  const response = await http.post<OperationJobResponse>(
    `/api/v1/database-instances/${databaseId}/operations/configuration-checks`,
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

/** 데이터베이스에 가장 최근 저장된 설정 차이 보고서를 조회합니다. 새 점검을 시작하지 않습니다. */
export async function getLatestConfigurationDrift(
  databaseId: number,
): Promise<ConfigurationDriftResponse> {
  const response = await http.get<ConfigurationDriftResponse>(
    `/api/v1/database-instances/${databaseId}/configuration-drifts/latest`,
  );

  return response.data;
}

/** 데이터베이스에 저장된 설정 차이 보고서 목록을 조회합니다. */
export async function getConfigurationDriftsByDatabase(
  databaseId: number,
): Promise<ConfigurationDriftResponse[]> {
  const response = await http.get<ConfigurationDriftResponse[]>(
    `/api/v1/database-instances/${databaseId}/configuration-drifts`,
  );

  return response.data;
}

/** 저장된 설정 차이 보고서 한 개와 파라미터별 차이를 조회합니다. */
export async function getConfigurationDrift(
  driftId: number,
): Promise<ConfigurationDriftResponse> {
  const response = await http.get<ConfigurationDriftResponse>(
    `/api/v1/configuration-drifts/${driftId}`,
  );

  return response.data;
}

/** 설정 적용을 요청하고 운영 작업 정보를 반환합니다.
 * 작업은 비동기로 완료됩니다. 등록을 재시도할 때는 선택적으로 지정한 멱등성 키를 재사용합니다. */
export async function createConfigurationApplyJob(
  databaseId: number,
  request: CreateConfigurationApplyJobRequest,
  idempotencyKey?: string,
): Promise<CreateConfigurationApplyJobResponse> {
  const response = await http.post<CreateConfigurationApplyJobResponse>(
    `/api/v1/database-instances/${databaseId}/operations/configuration-applies`,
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

/** 운영 작업에 연결된 설정 적용 결과를 조회합니다. */
export async function getConfigurationApplyByJobId(
  jobId: number,
): Promise<ConfigurationApplyResponse> {
  const response = await http.get<ConfigurationApplyResponse>(
    `/api/v1/jobs/${jobId}/configuration-apply`,
  );

  return response.data;
}

/** 적용 식별자로 저장된 설정 적용 기록을 조회합니다. */
export async function getConfigurationApply(
  applyId: number,
): Promise<ConfigurationApplyResponse> {
  const response = await http.get<ConfigurationApplyResponse>(
    `/api/v1/configuration-applies/${applyId}`,
  );

  return response.data;
}
