import { test } from "node:test";
import assert from "node:assert/strict";
import { gtidProgress } from "../src/features/cluster-observation/gtidProgress.ts";
const replica = {
  sourceInstanceId: "primary",
  serverUuid: "replica",
  observationFresh: true,
  sampledAt: "2026-12-26T00:00:00Z",
  validUntil: "2026-12-26T00:00:15Z",
  observation: {
    primaryUuid: "source",
    sourceUuid: "source",
    serverUuid: "replica",
    gtidComparisonValid: true,
    error: "",
    primaryExecutedGtid: "source:1-100",
    executedGtid: "source:1-80",
    receivedGtid: "source:81-90",
    missingGtid: "source:81-100",
    errantGtid: "",
  },
};
test("진행 중인 GTID와 빈 집합을 구분한다", () => {
  assert.equal(gtidProgress(replica, "primary", false, 0).status, "동기화 중");
  assert.equal(
    gtidProgress(
      { ...replica, observation: { ...replica.observation, missingGtid: "" } },
      "primary",
      false,
      0,
    ).status,
    "기준 GTID 적용 완료",
  );
});
test("오래된 관측·다른 Primary·누락 필드는 동기화 완료로 표시하지 않는다", () => {
  assert.equal(
    gtidProgress(replica, "primary", false, 15000).status,
    "비교 불가",
  );
  assert.equal(gtidProgress(replica, "other", false, 0).status, "비교 불가");
  assert.equal(
    gtidProgress({ ...replica, observation: {} }, "primary", false, 0).status,
    "비교 불가",
  );
  assert.equal(gtidProgress(replica, "primary", true, 0).status, "비교 불가");
});
