import { http } from "./http";
import type {
  ConnectionSummaryResponse,
  DatabaseSessionResponse,
  DatabaseUptimeResponse,
  DatabaseVersionResponse,
  LockWaitResponse,
  LongTransactionResponse,
  SlowQueryResponse,
} from "../types";

const diagnosticsBasePath = (databaseId: number) => {
  return `/api/v1/database-instances/${databaseId}/diagnostics`;
};

/** 등록된 데이터베이스의 엔진 버전을 조회합니다. */
export async function getDatabaseVersion(
  databaseId: number,
): Promise<DatabaseVersionResponse> {
  const response = await http.get<DatabaseVersionResponse>(
    `${diagnosticsBasePath(databaseId)}/version`,
  );

  return response.data;
}

/** 등록된 데이터베이스의 가동 시간을 초 단위로 조회합니다. */
export async function getDatabaseUptime(
  databaseId: number,
): Promise<DatabaseUptimeResponse> {
  const response = await http.get<DatabaseUptimeResponse>(
    `${diagnosticsBasePath(databaseId)}/uptime`,
  );

  return response.data;
}

/** 현재 연결 수, 설정된 최대 연결 수, 사용률을 조회합니다. */
export async function getConnectionSummary(
  databaseId: number,
): Promise<ConnectionSummaryResponse> {
  const response = await http.get<ConnectionSummaryResponse>(
    `${diagnosticsBasePath(databaseId)}/connections`,
  );

  return response.data;
}

/** 쿼리 미리보기와 경과 시간(초)을 포함한 현재 데이터베이스 세션을 조회합니다. */
export async function getDatabaseSessions(
  databaseId: number,
): Promise<DatabaseSessionResponse[]> {
  const response = await http.get<DatabaseSessionResponse[]>(
    `${diagnosticsBasePath(databaseId)}/sessions`,
  );

  return response.data;
}

/** 서버에서 정한 장기 실행 기준을 충족하는 트랜잭션을 조회합니다. 실행 시간 단위는 초입니다. */
export async function getLongTransactions(
  databaseId: number,
): Promise<LongTransactionResponse[]> {
  const response = await http.get<LongTransactionResponse[]>(
    `${diagnosticsBasePath(databaseId)}/long-transactions`,
  );

  return response.data;
}

/** 현재 대기 중인 트랜잭션·세션과 이를 차단하는 트랜잭션·세션의 관계를 조회합니다. */
export async function getLockWaits(
  databaseId: number,
): Promise<LockWaitResponse[]> {
  const response = await http.get<LockWaitResponse[]>(
    `${diagnosticsBasePath(databaseId)}/lock-waits`,
  );

  return response.data;
}

/** 집계된 느린 쿼리 통계를 조회합니다. 평균·최대 실행 시간 단위는 초입니다. */
export async function getSlowQueries(
  databaseId: number,
): Promise<SlowQueryResponse[]> {
  const response = await http.get<SlowQueryResponse[]>(
    `${diagnosticsBasePath(databaseId)}/slow-queries`,
  );

  return response.data;
}
