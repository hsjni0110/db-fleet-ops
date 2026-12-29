import type { TransitionEvent } from "./types";

export const transitionStages = [
  { id: "election", label: "후보 선출" },
  { id: "fencing", label: "Fencing" },
  { id: "data", label: "GTID 검증" },
  { id: "promotion", label: "승격" },
  { id: "routing", label: "라우팅" },
  { id: "service", label: "서비스 검증" },
] as const;

/** 이벤트의 실제 단계를 분류하며 후속 단계의 성공으로 이전 단계 완료를 추정하지 않습니다. */
export function transitionStage(phase: string): string {
  if (/^(CANDIDATE_|ELECTION_)/.test(phase)) return "election";
  if (/^(SOURCE_FENCED|WRITE_)/.test(phase)) return "fencing";
  if (/^(FINAL_GTID_|BEST_EFFORT_DATA_|CATCHUP_|PITR_APPROVAL_)/.test(phase))
    return "data";
  if (phase === "TARGET_PROMOTED") return "promotion";
  if (phase.startsWith("ROUTING_")) return "routing";
  if (phase === "SERVICE_COMMITTED") return "service";
  return "";
}

/** 화면에 표시할 단계 순서는 실제 최초 관측 순서이며 기록 없는 단계는 뒤에 둡니다. */
export function observedStages(events: TransitionEvent[]) {
  return transitionStages
    .map((stage) => ({
      ...stage,
      events: events.filter(
        (event) => transitionStage(event.phase) === stage.id,
      ),
      firstIndex: events.findIndex(
        (event) => transitionStage(event.phase) === stage.id,
      ),
    }))
    .sort(
      (a, b) =>
        (a.firstIndex < 0 ? Infinity : a.firstIndex) -
        (b.firstIndex < 0 ? Infinity : b.firstIndex),
    );
}
