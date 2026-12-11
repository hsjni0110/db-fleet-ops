import axios, { AxiosError } from "axios";

const DEFAULT_HTTP_TIMEOUT_MS = 10000;

export interface ProblemDetailResponse {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  instance?: string;
  errorCode?: string;
  requestId?: string;
  timestamp?: string;
  errors?: Array<{
    field: string;
    message: string;
  }>;
}

/** 설정된 API 주소와 10초 요청 제한 시간을 사용하는 공용 JSON HTTP 클라이언트입니다. */
export const http = axios.create({
  baseURL: import.meta.env.VITE_API_BASE_URL ?? "http://localhost:8080",
  timeout: DEFAULT_HTTP_TIMEOUT_MS,
  headers: {
    "Content-Type": "application/json",
  },
});

http.interceptors.response.use(
  (response) => response,
  (error) => {
    return Promise.reject(error);
  },
);

/** 호출자가 지정한 접두사로 새 요청 키를 만듭니다. 같은 요청을 재시도할 때는 이 키를 재사용합니다. */
export function createIdempotencyKey(prefix: string): string {
  const random = crypto.randomUUID?.() ?? `${Date.now()}-${Math.random()}`;

  return `${prefix}-${random}`;
}

/** Axios 응답 본문을 오류 상세 정보로 반환합니다. 응답 본문이 없으면 null을 반환합니다. */
export function getProblemDetail(error: unknown): ProblemDetailResponse | null {
  if (!axios.isAxiosError(error)) {
    return null;
  }

  const axiosError = error as AxiosError<ProblemDetailResponse>;

  return axiosError.response?.data ?? null;
}

/** 서버의 애플리케이션 오류 코드를 추출합니다. 코드가 없으면 null을 반환합니다. */
export function getApiErrorCode(error: unknown): string | null {
  return getProblemDetail(error)?.errorCode ?? null;
}

/** 오류 상세, 필드 오류, 원래 오류에서 표시할 메시지를 선택합니다. 모두 없으면 기본 메시지를 사용합니다. */
export function getApiErrorMessage(error: unknown): string {
  const problem = getProblemDetail(error);

  if (problem?.detail) {
    return problem.detail;
  }

  if (problem?.title) {
    return problem.title;
  }

  if (problem?.errors && problem.errors.length > 0) {
    return problem.errors
      .map((item) => `${item.field}: ${item.message}`)
      .join(", ");
  }

  if (error instanceof Error) {
    return error.message;
  }

  return "Unknown error occurred.";
}

/** 서버가 해당 오류를 데이터베이스 연결 불가로 분류했는지 확인합니다. */
export function isDatabaseNotReachableError(error: unknown): boolean {
  return getApiErrorCode(error) === "DBOPS-DATABASE-40001";
}
