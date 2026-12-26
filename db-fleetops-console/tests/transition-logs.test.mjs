import { test } from "node:test";
import assert from "node:assert/strict";
import {
  orderedLogs,
  filterLogs,
  surroundingLogs,
  selectedLog,
} from "../src/features/cluster-observation/transitionLogs.ts";
const event = (id, phase, extra = {}) => ({
  id,
  phase,
  status: "COMPLETED",
  evidenceSource: "AGENT",
  reason: null,
  occurredAt: `2026-12-24T07:14:0${id}Z`,
  ...extra,
});
const logs = [
  event("1", "SOURCE_FENCED"),
  event("2", "TARGET_PROMOTED"),
  event("3", "ROUTING_APPLIED", {
    status: "REQUIRES_INSPECTION",
    reason: "Proxy 응답 유실",
    evidenceSource: "CONTROLLER",
  }),
  event("4", "RECONCILED"),
];
test("메시지·출처·중단 상태를 함께 검색한다", () => {
  assert.deepEqual(
    filterLogs(logs, {
      query: "proxy 유실",
      source: "CONTROLLER",
      problemsOnly: true,
    }).map((e) => e.id),
    ["3"],
  );
  assert.equal(
    filterLogs(logs, { query: "proxy", source: "AGENT", problemsOnly: false })
      .length,
    0,
  );
});
test("앞뒤 로그는 검색에 숨겨진 정상 단계도 포함한다", () => {
  assert.deepEqual(
    surroundingLogs(logs, "3").map((e) => e.id),
    ["1", "2", "3", "4"],
  );
  assert.deepEqual(surroundingLogs(logs, "missing"), []);
});
test("중단 기록을 우선 선택하고 수동 선택은 갱신 후에도 유지한다", () => {
  assert.equal(selectedLog(logs, "")?.id, "3");
  assert.equal(selectedLog(logs, "1")?.id, "1");
  assert.equal(
    selectedLog(
      logs.filter((e) => e.id !== "3"),
      "",
    )?.id,
    "4",
  );
  assert.equal(selectedLog([], ""), undefined);
});
test("시간순 정렬에서 미기록 시각은 끝에 두고 보호 복구 로그는 제외한다", () => {
  const result = orderedLogs([
    event("5", "PROTECTION_PENDING"),
    event("6", "REQUESTED", { occurredAt: null }),
    ...logs.toReversed(),
  ]);
  assert.deepEqual(
    result.map((e) => e.id),
    ["1", "2", "3", "4", "6"],
  );
});
