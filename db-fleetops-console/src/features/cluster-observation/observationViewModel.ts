import type { Cluster, Replica, HAStatus } from "../../api/clusterApi";
import type { ObservationTone, TopologyNode, TopologyEdge } from "./types";

export const stateLabels: Record<string, string> = {
  UNKNOWN: "상태 확인 불가",
  HEALTHY: "정상",
  SUSPECT: "장애 의심",
  CONFIRMED: "장애 확인",
  ROUTING_FAILURE: "엔드포인트 장애",
  FAILOVER_DECISION: "자동 Failover 판단",
  REQUESTED: "전환 요청",
  EXECUTING: "전환 실행",
  BLOCKED: "전환 중단",
  REQUIRES_INSPECTION: "수동 점검 필요",
  SERVICE_RESTORED: "서비스 복구 완료",
  PROTECTED: "백업·Replica 복구 완료",
  DEGRADED: "백업·Replica 미복구",
  PENDING: "확인 대기",
  PROTECTION_PENDING: "백업·Replica 복구 대기",
  PROTECTION_RESTORED: "백업·Replica 복구 완료",
  CREATING: "생성 중",
  CATCHING_UP: "동기화 중",
  READY: "Ready",
  DRAINING: "Draining",
  STOPPED: "중지",
  QUARANTINED: "격리",
  PRIMARY: "Primary",
  WRITE_DRAIN_STARTED: "트랜잭션 Drain 시작",
  WRITE_DRAIN_ABORTED: "트랜잭션 Drain 중단",
  WRITE_PAUSE_STARTED: "쓰기 중지 시작",
  WRITE_PAUSE_BUDGET_EXCEEDED: "쓰기 중지 타임아웃",
  BEST_EFFORT_DATA_VERIFIED: "가용성 우선 검증",
  FINAL_GTID_VERIFIED: "최종 GTID 검증",
  SOURCE_FENCED: "Primary Fencing 완료",
  TARGET_PROMOTED: "Replica 승격",
  ROUTING_APPLIED: "라우팅 적용",
  ROUTING_CONFIRMED_AFTER_RESPONSE_LOSS: "응답 유실 후 라우팅 확인",
  SERVICE_COMMITTED: "쓰기 트랜잭션 검증",
  RECONCILED: "실행 결과 재확인",
  PITR_APPROVAL_VERIFIED: "PITR 승인 검증",
  STARTED: "시작",
  ABORTED: "중단",
  EXCEEDED: "제한 초과",
  COMPLETED: "완료",
};
export const pathLabels: Record<string, string> = {
  SERVICE: "서비스 엔드포인트",
  DIRECT: "Primary 직접 접속",
  MANAGEMENT: "Agent 내부 접속",
};

/** 저장된 코드의 한국어 표시명을 반환합니다. 알려지지 않은 코드는 원문을 유지합니다. */
export function stateLabel(state: string): string {
  return stateLabels[state] ?? state;
}

/** 서버 시계의 남은 유효 시간에서 전체 요청·표시 경과 시간을 빼서 만료를 보수적으로 판단합니다. */
export function isObservationCurrent(
  sampledAt: string | undefined,
  validUntil: string | null | undefined,
  elapsedMillis: number,
) {
  const remaining = Date.parse(validUntil ?? "") - Date.parse(sampledAt ?? "");
  return (
    Number.isFinite(remaining) &&
    elapsedMillis >= 0 &&
    remaining > elapsedMillis
  );
}

function pathObservation(
  path: HAStatus["paths"][string] | undefined,
  sampledAt: string | undefined,
  elapsedMillis: number,
): { tone: ObservationTone; status: string } {
  if (
    !path?.known ||
    !isObservationCurrent(sampledAt, path.validUntil, elapsedMillis)
  )
    return { tone: "unknown", status: "상태 확인 불가" };
  if (path.failures > 0)
    return { tone: "failed", status: `접속 실패 ${path.failures}회` };
  if (path.successes > 0)
    return { tone: "healthy", status: `접속 성공 ${path.successes}회` };
  return { tone: "unknown", status: "상태 확인 불가" };
}

/** 서버의 판정과 라우팅 보고를 표시합니다. 화면에서 승격 적격성을 계산하지 않습니다. */
export function buildTopology(
  cluster: Cluster,
  replicas: Replica[],
  ha: HAStatus | null,
  stale: boolean,
  elapsedMillis = 0,
) {
  const unavailable = stale || !ha;
  const proxy = pathObservation(
    unavailable ? undefined : ha.paths.SERVICE,
    ha?.sampledAt,
    elapsedMillis,
  );
  const primary = pathObservation(
    unavailable ? undefined : ha.paths.DIRECT,
    ha?.sampledAt,
    elapsedMillis,
  );
  const nodes: TopologyNode[] = [
    {
      id: "proxy",
      role: "HAProxy",
      ...proxy,
      reason: "",
      observedAt: ha?.paths.SERVICE?.observedAt ?? null,
      lag: "해당 없음",
      routing: `쓰기 ${cluster.writePort ?? "미구성"} / 읽기 ${cluster.readPort ?? "미구성"}`,
    },
    {
      id: cluster.primaryInstanceId,
      role: "Primary",
      ...primary,
      reason: unavailable
        ? "헬스 체크 결과가 없거나 만료됐습니다."
        : ha.assessment.state === "HEALTHY"
          ? ""
          : ha.assessment.reason,
      observedAt: ha?.paths.DIRECT?.observedAt ?? null,
      lag: "해당 없음",
      routing: "쓰기 대상",
    },
  ];
  const edges: TopologyEdge[] = [
    {
      id: "write",
      source: "proxy",
      target: cluster.primaryInstanceId,
      kind: "write",
      label: "쓰기 경로",
      active: proxy.tone === "healthy",
    },
  ];
  const seen = new Set([cluster.primaryInstanceId]);
  for (const replica of [...replicas].sort((a, b) =>
    a.instanceId.localeCompare(b.instanceId),
  )) {
    if (seen.has(replica.instanceId)) continue;
    seen.add(replica.instanceId);
    const known =
      !unavailable &&
      replica.observationFresh === true &&
      isObservationCurrent(
        replica.sampledAt,
        replica.validUntil,
        elapsedMillis,
      );
    const tone: ObservationTone = !known
      ? "unknown"
      : replica.eligible
        ? "healthy"
        : ["BLOCKED", "QUARANTINED"].includes(replica.state)
          ? "failed"
          : "warning";
    const lag = replica.observation.lagSeconds;
    nodes.push({
      id: replica.instanceId,
      role: replica.state === "PRIMARY" ? "이전 Primary" : "Replica",
      status: known ? stateLabel(replica.state) : "상태 확인 불가",
      tone,
      reason: replica.reason ?? "",
      observedAt: replica.observedAt,
      lag:
        known && typeof lag === "number" && Number.isFinite(lag) && lag >= 0
          ? `${lag}초`
          : "미확인",
      routing: !known
        ? "미확인"
        : replica.routingState === "APPLIED"
          ? "적용 완료"
          : stateLabel(replica.routingState),
    });
    // 마지막 구성 관계와 현재 상태를 구분한다. 선이 존재해도 복제 정상이라는 뜻은 아니다.
    if (replica.sourceInstanceId && replica.state !== "PRIMARY") {
      edges.push({
        id: `replication-${replica.instanceId}`,
        source: replica.sourceInstanceId,
        target: replica.instanceId,
        kind: "replication",
        label: "Replication",
        active: known && replica.eligible,
      });
    }
    edges.push({
      id: `read-${replica.instanceId}`,
      source: "proxy",
      target: replica.instanceId,
      kind: "read",
      label: "읽기 경로",
      active: known && replica.eligible && replica.routingState === "APPLIED",
    });
  }
  return {
    nodes: [
      nodes[0]!,
      ...nodes.slice(1).sort((a, b) => a.id.localeCompare(b.id)),
    ],
    edges,
  };
}
