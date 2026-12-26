import type { HAConfiguration, HAStatus } from "../../api/clusterApi";

export const strategyOptions = [
  {
    value: "LOSSLESS",
    label: "무손실 우선",
    description: "Primary의 최종 GTID를 확인할 수 없으면 전환을 중단합니다.",
  },
  {
    value: "BEST_EFFORT",
    label: "가용성 우선",
    description:
      "Primary 종료 시에도 Fencing·Replica 검증 후 승격합니다. 미복제 트랜잭션이 유실될 수 있습니다.",
  },
] as const;

/** 기존 정책이 없으면 자동 전환을 끈 무손실 우선 설정으로 시작합니다. */
export function policyDraft(policy?: HAStatus["policy"]): HAConfiguration {
  return {
    enabled: policy?.enabled ?? false,
    strategy: policy?.strategy ?? "LOSSLESS",
    dataLossAccepted: policy?.dataLossAccepted ?? false,
    intervalMillis: policy?.intervalMillis ?? 2000,
    sqlTimeoutMillis: policy?.sqlTimeoutMillis ?? 1000,
    freshnessMillis: policy?.freshnessMillis ?? 6000,
    failureThreshold: policy?.failureThreshold ?? 3,
    recoveryThreshold: policy?.recoveryThreshold ?? 2,
    ...(policy ? { expectedPolicyVersion: policy.version } : {}),
  };
}

/** 화면의 입력 오류를 안내합니다. 최종 정책 검증과 버전 충돌 처리는 서버가 담당합니다. */
export function policyValidationError(policy: HAConfiguration): string {
  if (!strategyOptions.some((option) => option.value === policy.strategy))
    return "전환 전략을 선택하세요.";
  if (policy.strategy === "BEST_EFFORT" && !policy.dataLossAccepted)
    return "가용성 우선 전략은 데이터 유실 가능성에 동의해야 저장할 수 있습니다.";
  const numbers = [
    policy.intervalMillis,
    policy.sqlTimeoutMillis,
    policy.freshnessMillis,
    policy.failureThreshold,
    policy.recoveryThreshold,
  ];
  if (numbers.some((value) => !Number.isSafeInteger(value)))
    return "헬스 체크 설정은 정수로 입력하세요.";
  if (
    policy.intervalMillis < 1000 ||
    policy.sqlTimeoutMillis < 1 ||
    policy.sqlTimeoutMillis > 10000 ||
    policy.sqlTimeoutMillis >= policy.intervalMillis ||
    policy.freshnessMillis <= policy.intervalMillis
  )
    return "주기는 1초 이상, SQL 타임아웃은 주기 미만, 유효 시간은 주기보다 길어야 합니다.";
  if (
    [policy.failureThreshold, policy.recoveryThreshold].some(
      (value) => value < 1 || value > 64,
    )
  )
    return "장애·복구 임계값은 1~64회로 입력하세요.";
  return "";
}

/** 저장 요청에 편집 시작 시점의 정책 버전을 유지합니다. 무손실 전략에는 유실 동의를 전송하지 않습니다. */
export function policyRequest(policy: HAConfiguration): HAConfiguration {
  const error = policyValidationError(policy);
  if (error) throw new Error(error);
  return {
    ...policy,
    dataLossAccepted:
      policy.strategy === "BEST_EFFORT" && policy.dataLossAccepted,
  };
}

export function strategyLabel(strategy: string | undefined): string {
  return (
    strategyOptions.find((option) => option.value === strategy)?.label ??
    (strategy === undefined ? "무손실 우선" : strategy)
  );
}
