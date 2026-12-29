import {
  eventTitle,
  eventDescription,
  statusLabel,
} from "./transitionDescriptions.ts";
import type { TransitionEvent } from "./types";

export interface LogFilter {
  query: string;
  source: string;
  problemsOnly: boolean;
  electionOnly?: boolean;
}
const PROBLEM_STATUSES = new Set([
  "BLOCKED",
  "REQUIRES_INSPECTION",
  "ABORTED",
  "EXCEEDED",
  "FAILED",
  "REJECTED",
]);

export function isProblem(event: TransitionEvent): boolean {
  return (
    PROBLEM_STATUSES.has(event.status) ||
    /_(ABORTED|EXCEEDED|FAILED)$/.test(event.phase)
  );
}

/** 출처별 시각으로 정렬하며 서로 다른 시계의 시간 차이를 소요 시간으로 계산하지 않습니다. */
export function orderedLogs(events: TransitionEvent[]): TransitionEvent[] {
  const timestamp = (event: TransitionEvent) => {
    const value = event.occurredAt ? Date.parse(event.occurredAt) : NaN;
    return Number.isFinite(value) ? value : Infinity;
  };
  return events
    .filter((event) => !event.phase.startsWith("PROTECTION_"))
    .slice()
    .sort((left, right) => timestamp(left) - timestamp(right));
}

export function filterLogs(
  events: TransitionEvent[],
  filter: LogFilter,
): TransitionEvent[] {
  const terms = filter.query
    .trim()
    .toLocaleLowerCase()
    .split(/\s+/)
    .filter(Boolean);
  return events.filter((event) => {
    const text = [
      eventTitle(event.phase),
      eventDescription(event),
      statusLabel(event.status),
      event.phase,
      event.status,
      event.reason,
      event.evidenceSource,
      event.targetInstanceId,
      event.id,
    ]
      .join(" ")
      .toLocaleLowerCase();
    return (
      (!filter.electionOnly || /^(CANDIDATE_|ELECTION_)/.test(event.phase)) &&
      (!filter.source || event.evidenceSource === filter.source) &&
      (!filter.problemsOnly || isProblem(event)) &&
      terms.every((term) => text.includes(term))
    );
  });
}

/** 검색 결과에서 선택한 사건의 앞뒤 원본 기록을 함께 조회합니다. */
export function surroundingLogs(
  events: TransitionEvent[],
  id: string,
  radius = 2,
): TransitionEvent[] {
  const index = events.findIndex((event) => event.id === id);
  return index < 0
    ? []
    : events.slice(Math.max(0, index - radius), index + radius + 1);
}

export function selectedLog(
  events: TransitionEvent[],
  id: string,
): TransitionEvent | undefined {
  return (
    events.find((event) => event.id === id) ??
    [...events].reverse().find(isProblem) ??
    events.at(-1)
  );
}
