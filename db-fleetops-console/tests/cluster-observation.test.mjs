import { test } from "node:test";
import assert from "node:assert/strict";
import { buildTopology } from "../src/features/cluster-observation/observationViewModel.ts";
import { latestRequest } from "../src/features/cluster-observation/latestRequest.ts";

const cluster = {
  clusterId: "c1",
  primaryInstanceId: "db-a",
  hostId: "host",
  writePort: 3307,
  readPort: 3308,
};
const replica = {
  instanceId: "db-b",
  sourceInstanceId: "db-a",
  observationFresh: true,
  validUntil: "2026-12-24T00:00:15Z",
  sampledAt: "2026-12-24T00:00:00Z",
  state: "READY",
  eligible: true,
  observedAt: "2026-12-24T00:00:00Z",
  routingState: "APPLIED",
  observation: { lagSeconds: 0 },
  reason: null,
};
const ha = {
  sampledAt: "2026-12-24T00:00:00Z",
  assessment: { state: "HEALTHY", reason: "정상" },
  paths: {
    DIRECT: {
      known: true,
      failures: 0,
      successes: 3,
      validUntil: "2026-12-24T00:00:06Z",
    },
    SERVICE: {
      known: true,
      failures: 0,
      successes: 3,
      validUntil: "2026-12-24T00:00:06Z",
    },
  },
};

test("실패하거나 만료된 조회를 현재 정상으로 표시하지 않는다", () => {
  for (const stale of [true, false]) {
    const model = buildTopology(cluster, [replica], stale ? ha : null, stale);
    assert.equal(model.nodes.length, 3);
    assert.ok(model.nodes.every((node) => node.tone === "unknown"));
    assert.ok(model.edges.every((edge) => !edge.active));
  }
});
test("승격된 인스턴스를 중복 표시하지 않고 노드 순서를 식별자로 고정한다", () => {
  const model = buildTopology(
    cluster,
    [replica, { ...replica, instanceId: "db-a", state: "PRIMARY" }],
    ha,
    false,
  );
  assert.equal(model.nodes.filter((node) => node.id === "db-a").length, 1);
  assert.deepEqual(
    model.nodes.map((node) => node.id),
    ["proxy", "db-a", "db-b"],
  );
});
test("미확인 lag를 0으로 표시하지 않으며 라우팅 실패 연결은 비활성이다", () => {
  const model = buildTopology(
    cluster,
    [
      {
        ...replica,
        routingState: "ERROR",
        observation: { lagSeconds: null },
        eligible: false,
      },
    ],
    ha,
    false,
  );
  assert.equal(model.nodes.find((n) => n.id === "db-b").lag, "미확인");
  assert.equal(model.edges.find((e) => e.kind === "read").active, false);
});
test("이전 클러스터의 늦은 응답과 오류는 새 요청 결과를 덮어쓰지 않는다", async () => {
  const request = latestRequest();
  const applied = [];
  let resolveOld;
  const old = request.run(
    () => new Promise((resolve) => (resolveOld = resolve)),
    (v) => applied.push(v),
    () => applied.push("error"),
  );
  await request.run(
    async () => "new",
    (v) => applied.push(v),
    () => applied.push("error"),
  );
  resolveOld("old");
  await old;
  assert.deepEqual(applied, ["new"]);
  let rejectOld;
  const failing = request.run(
    () => new Promise((_, reject) => (rejectOld = reject)),
    (v) => applied.push(v),
    () => applied.push("error"),
  );
  request.cancel();
  rejectOld(new Error("late"));
  await failing;
  assert.deepEqual(applied, ["new"]);
});

test("이전 Primary를 복제하는 사본을 현재 Primary에 연결하지 않는다", () => {
  const model = buildTopology(
    cluster,
    [{ ...replica, sourceInstanceId: "old-primary" }],
    ha,
    false,
  );
  assert.equal(
    model.edges.find((e) => e.kind === "replication").source,
    "old-primary",
  );
  const unknown = buildTopology(
    cluster,
    [{ ...replica, sourceInstanceId: null }],
    ha,
    false,
  );
  assert.equal(unknown.edges.filter((e) => e.kind === "replication").length, 0);
});

test("수신 시각이 새로워도 요청 경과 시간이 관측 유효 기한을 넘으면 미확인이다", () => {
  const timed = {
    ...ha,
    sampledAt: "2026-12-24T00:00:00Z",
    paths: {
      DIRECT: {
        known: true,
        failures: 0,
        successes: 3,
        validUntil: "2026-12-24T00:00:02Z",
      },
      SERVICE: {
        known: true,
        failures: 0,
        successes: 3,
        validUntil: "2026-12-24T00:00:02Z",
      },
    },
  };
  const model = buildTopology(
    cluster,
    [
      {
        ...replica,
        sampledAt: "2026-12-24T00:00:00Z",
        observedAt: "2026-12-23T23:59:46Z",
        validUntil: "2026-12-24T00:00:01Z",
      },
    ],
    timed,
    false,
    2000,
  );
  assert.equal(model.nodes.find((n) => n.id === "db-a").tone, "unknown");
  assert.equal(model.nodes.find((n) => n.id === "db-b").tone, "unknown");
});
test("API가 유효 기한을 제공하지 않으면 이전 정상 상태를 사용하지 않는다", () => {
  const missing = {
    ...ha,
    paths: { DIRECT: { known: true, successes: 3, failures: 0 } },
  };
  assert.equal(
    buildTopology(cluster, [], missing, false).nodes.find(
      (n) => n.id === "db-a",
    ).tone,
    "unknown",
  );
});

test("복제 관측보다 라우팅 관측이 먼저 만료되면 읽기 경로를 정상으로 유지하지 않는다", () => {
  const model = buildTopology(
    cluster,
    [{ ...replica, validUntil: "2026-12-24T00:00:01Z" }],
    ha,
    false,
    1500,
  );
  assert.equal(model.nodes.find((node) => node.id === "db-b").tone, "unknown");
  assert.equal(model.edges.find((edge) => edge.kind === "read").active, false);
});
