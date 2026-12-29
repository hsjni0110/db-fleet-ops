import type { Replica } from "../../api/clusterApi";
import { isObservationCurrent } from "./observationViewModel.ts";

/** 비교 기준과 Replica 신원이 일치하고 관측이 만료되지 않은 경우에만 동기화 상태를 판정합니다. */
export function gtidProgress(
  replica: Replica,
  primaryId: string,
  stale: boolean,
  elapsedMillis: number,
) {
  const observation = replica.observation;
  const current =
    !stale &&
    replica.sourceInstanceId === primaryId &&
    replica.observationFresh &&
    isObservationCurrent(
      replica.sampledAt,
      replica.validUntil,
      elapsedMillis,
    ) &&
    observation.gtidComparisonValid === true &&
    observation.error === "" &&
    typeof observation.sourceUuid === "string" &&
    observation.sourceUuid !== "" &&
    observation.primaryUuid === observation.sourceUuid &&
    observation.serverUuid === replica.serverUuid;
  const field = (key: string) =>
    typeof observation[key] === "string" ? (observation[key] as string) : null;
  const missing = field("missingGtid");
  const errant = field("errantGtid");
  const status =
    !current || missing === null || errant === null
      ? "비교 불가"
      : errant !== ""
        ? "GTID 불일치"
        : missing !== ""
          ? "동기화 중"
          : "기준 GTID 적용 완료";
  return {
    current,
    status,
    primary: field("primaryExecutedGtid"),
    received: field("receivedGtid"),
    executed: field("executedGtid"),
    unreceived: field("unreceivedGtid"),
    pending: field("pendingGtid"),
    missing,
    errant,
  };
}
