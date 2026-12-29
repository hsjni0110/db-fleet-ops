import { test } from "node:test";
import assert from "node:assert/strict";
import {
  observedStages,
  transitionStage,
} from "../src/features/cluster-observation/transitionFlow.ts";
test("실제 단계 순서를 보존하고 누락된 단계를 성공으로 추정하지 않는다", () => {
  const events = [
    { phase: "CANDIDATE_SELECTED" },
    { phase: "FINAL_GTID_VERIFIED" },
    { phase: "SOURCE_FENCED" },
    { phase: "TARGET_PROMOTED" },
  ];
  const stages = observedStages(events);
  assert.deepEqual(
    stages.slice(0, 4).map((s) => s.id),
    ["election", "data", "fencing", "promotion"],
  );
  assert.equal(stages.find((s) => s.id === "service").events.length, 0);
  assert.equal(transitionStage("SERVICE_RESTORED"), "");
  assert.equal(transitionStage("CATCHUP_STARTED"), "data");
});
