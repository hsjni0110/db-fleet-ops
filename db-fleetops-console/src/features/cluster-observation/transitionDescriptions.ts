import type { TransitionEvent } from "./types";

const events: Record<string, [string, string]> = {
  REQUESTED: [
    "전환 요청 접수",
    "전환 요청이 등록되었습니다. DB 변경이 완료되었다는 의미는 아닙니다.",
  ],
  EXECUTING: [
    "전환 실행 시작",
    "Controller가 DB 변경 실행 단계로 전환했습니다. 이후 실제 실행 결과는 Agent 기록을 확인하세요.",
  ],
  CANDIDATE_CHECK: [
    "승격 후보 검증",
    "Replica의 상태·서버 식별 정보·GTID 관측값을 검사합니다. 통과해도 아직 승격된 상태는 아닙니다.",
  ],
  CANDIDATE_GTID_COMPARE: [
    "후보 간 GTID 비교",
    "후보의 적용·수신 GTID 집합이 비교 대상 후보의 트랜잭션을 포함하는지 검사합니다.",
  ],
  CANDIDATE_SELECTED: [
    "승격 후보 선정",
    "Controller가 승격 대상을 선택했습니다. Agent의 재검증과 기존 Primary 쓰기 차단이 남아 있습니다.",
  ],
  CANDIDATE_EXCLUDED: [
    "승격 후보 제외",
    "이 Replica를 이번 선출 대상에서 제외했습니다. 제외 이유는 원본 메시지에 기록됩니다.",
  ],
  ELECTION_BLOCKED: [
    "후보 선출 중단",
    "안전하게 승격할 후보를 확정하지 못해 선출을 중단했습니다.",
  ],
  WRITE_DRAIN_STARTED: [
    "기존 쓰기 종료 대기",
    "진행 중인 쓰기 트랜잭션이 끝나기를 기다리기 시작했습니다.",
  ],
  WRITE_DRAIN_ABORTED: [
    "쓰기 종료 대기 중단",
    "쓰기 종료 조건을 충족하지 못해 대기를 중단했습니다.",
  ],
  WRITE_PAUSE_STARTED: [
    "쓰기 일시 중지 시작",
    "전환을 위한 쓰기 중지 시간 측정을 시작했습니다. 서비스 재개까지의 제한 시간을 확인합니다.",
  ],
  WRITE_PAUSE_BUDGET_EXCEEDED: [
    "쓰기 중지 제한 시간 초과",
    "허용된 쓰기 중지 시간을 초과했습니다. 이 기록만으로 원래 상태로 복구되었다고 판단할 수는 없습니다.",
  ],
  FINAL_GTID_VERIFIED: [
    "최종 GTID 검증",
    "기존 Primary의 최종 GTID와 후보의 누락·독립 트랜잭션 여부를 검증했습니다.",
  ],
  BEST_EFFORT_DATA_VERIFIED: [
    "가용성 우선 데이터 검증",
    "확인 가능한 후보 GTID와 수신 로그 적용 결과를 검증했습니다. 기존 Primary의 미전송 트랜잭션까지 보존되었다는 의미는 아닙니다.",
  ],
  CATCHUP_STARTED: [
    "미적용 트랜잭션 적용 시작",
    "후보가 필요한 트랜잭션을 적용하도록 동기화 대기를 시작했습니다. 적용 완료 기록은 아닙니다.",
  ],
  SOURCE_FENCED: [
    "기존 Primary 쓰기 차단",
    "기존 Primary의 쓰기를 차단한 결과가 기록되었습니다. 사용한 차단 방식과 근거는 원본 메시지를 확인하세요.",
  ],
  PITR_APPROVAL_VERIFIED: [
    "PITR 전환 승인 검증",
    "복구본 전환에 필요한 운영자 승인과 검증 조건을 확인했습니다.",
  ],
  TARGET_PROMOTED: [
    "Replica 승격",
    "대상 Replica를 쓰기 가능한 Primary로 전환했습니다. 서비스 엔드포인트의 연결 확인은 별도 단계입니다.",
  ],
  ROUTING_APPLIED: [
    "서비스 라우팅 변경",
    "서비스 요청이 새 Primary로 향하도록 라우팅을 변경했습니다.",
  ],
  ROUTING_CONFIRMED_AFTER_RESPONSE_LOSS: [
    "응답 유실 후 라우팅 확인",
    "라우팅 변경 응답을 받지 못해 실제 상태를 다시 조회하고 변경 결과를 확인했습니다.",
  ],
  SERVICE_COMMITTED: [
    "서비스 경유 쓰기 검증",
    "서비스 엔드포인트를 통해 검증 트랜잭션의 커밋을 확인했습니다.",
  ],
  SERVICE_RESTORED: [
    "서비스 재개 확인",
    "Controller가 서비스 재개 결과를 반영했습니다. 모든 Replica 복구가 완료되었다는 의미는 아닙니다.",
  ],
  RECONCILED: [
    "실제 실행 결과 재확인",
    "미확정 작업의 실제 DB·라우팅 상태를 다시 조회했습니다. 재조회 완료만으로 전환 성공을 뜻하지 않으며, 서비스 재개 확인 결과를 함께 확인해야 합니다.",
  ],
  BLOCKED: [
    "전환 중단",
    "전환을 계속할 조건을 충족하지 못했습니다. 중단 원인은 원본 메시지를 확인하세요.",
  ],
  REQUIRES_INSPECTION: [
    "전환 결과 확인 필요",
    "DB 변경이 실행되었을 가능성이 있어 결과를 확정하지 못했습니다. 실제 DB와 라우팅 상태 확인이 필요합니다.",
  ],
};
const statuses: Record<string, string> = {
  REQUESTED: "요청 접수",
  QUEUED: "실행 대기",
  EXECUTING: "실행 중",
  STARTED: "시작",
  COMPLETED: "단계 완료",
  PASSED: "검증 통과",
  REJECTED: "조건 미충족",
  SELECTED: "후보 선정",
  EXCLUDED: "후보 제외",
  BLOCKED: "중단",
  ABORTED: "중단",
  EXCEEDED: "시간 초과",
  FAILED: "실패",
  REQUIRES_INSPECTION: "결과 미확정",
  SERVICE_RESTORED: "서비스 재개",
};
export const logRoles = {
  controller: {
    label: "Controller",
    help: "FleetOps 서버의 전환 제어 로직입니다. 관측 결과와 HA 정책으로 후보를 선정하고 실행을 지시하며, Agent가 보고한 결과를 기록합니다.",
  },
  agent: {
    label: "Agent",
    help: "DB 호스트에서 동작하는 실행 프로그램입니다. MySQL·Docker·프록시의 상태를 확인하고 쓰기 차단, 승격, 라우팅 변경을 수행합니다. 이 로그는 Agent가 보고한 실행 근거이며 실시간 스트리밍 로그는 아닙니다.",
  },
};
/** 원본 이벤트 코드는 유지하고 화면에서만 확인된 의미를 설명합니다. */
export function eventTitle(phase: string) {
  return events[phase]?.[0] ?? `미등록 이벤트 (${phase})`;
}
export function eventDescription(event: TransitionEvent) {
  if (event.status === "REQUIRES_INSPECTION") {
    return "실제 실행 결과를 확정하지 못했습니다. 원본 메시지와 DB·라우팅 상태를 확인해야 합니다.";
  }
  if (["FAILED", "REJECTED", "BLOCKED", "ABORTED", "EXCEEDED"].includes(event.status)) {
    return `${eventTitle(event.phase)} 단계가 ${statusLabel(event.status)} 상태로 기록되었습니다. 구체적인 조건과 원인은 원본 메시지를 확인하세요.`;
  }
  return (
    events[event.phase]?.[1] ??
    "설명이 등록되지 않은 이벤트입니다. 원본 코드와 메시지를 확인하세요."
  );
}
export function statusLabel(status: string) {
  return statuses[status] ?? `미등록 상태 (${status})`;
}
export function sourceLabel(source: string) {
  return source === "AGENT"
    ? "Agent"
    : source === "CONTROLLER"
      ? "Controller"
      : source;
}
export const evidenceLabels: Record<string, string> = {
  phase: "원본 이벤트 코드",
  status: "원본 상태 코드",
  source: "로그 출처",
  occurredAt: "발생 시각",
  recordedAt: "서버 기록 시각",
  targetInstanceId: "대상 인스턴스 ID",
  eventId: "이벤트 ID",
  transitionId: "전환 ID",
  jobId: "작업 ID",
  reason: "원본 메시지",
  sourceInstanceId: "기존 Primary ID",
  strategy: "전환 전략",
  policyVersion: "적용된 정책 버전",
  mutationStarted: "DB 변경 단계 진입",
  serviceRestored: "서비스 재개 확인",
  dataLossPossible: "데이터 유실 가능성",
  fenced: "기존 Primary 쓰기 차단 확인",
  wholeSeedVerified: "초기 복제본 검증",
  finalGtidIncluded: "최종 GTID 포함 확인",
  errantFree: "독립 트랜잭션 없음 확인",
  candidateSetVerified: "후보 GTID 집합 검증",
  relayLogApplied: "수신 로그 적용 확인",
  pitrVerified: "PITR 검증",
  verified: "검증 통과",
  finalGtid: "기존 Primary 최종 GTID",
  sourceRuntimeId: "기존 Primary 컨테이너 ID",
  targetRuntimeId: "대상 컨테이너 ID",
  sourceUuid: "기존 Primary 서버 UUID",
  targetUuid: "대상 서버 UUID",
};
