import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp } from "vue";
import { renderToString } from "vue/server-renderer";
test("복제 지연을 트랜잭션 수로 표시하고 만료된 값으로 진행률을 만들지 않는다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { default: Component } = await server.ssrLoadModule(
      "/src/features/cluster-observation/components/ReplicationProgress.vue",
    );
    const uuid = "11111111-1111-1111-1111-111111111111";
    const observation = {
      primaryUuid: uuid,
      sourceUuid: uuid,
      serverUuid: "replica",
      gtidComparisonValid: true,
      error: "",
      primaryExecutedGtid: `${uuid}:1-100`,
      executedGtid: `${uuid}:1-80`,
      receivedGtid: `${uuid}:1-90`,
      missingGtid: `${uuid}:81-100`,
      unreceivedGtid: `${uuid}:91-100`,
      pendingGtid: `${uuid}:81-90`,
      errantGtid: "",
    };
    const props = {
      replicas: [
        {
          instanceId: "replica",
          state: "READY",
          sourceInstanceId: "primary",
          serverUuid: "replica",
          observationFresh: true,
          sampledAt: "2026-12-28T00:00:00Z",
          validUntil: "2026-12-28T00:00:15Z",
          observation,
        },
      ],
      primaryId: "primary",
      stale: false,
      elapsedMillis: 0,
      timeline: null,
    };
    const fresh = await renderToString(createSSRApp(Component, props));
    assert.match(fresh, /80 \/ 100 트랜잭션 적용/);
    assert.match(fresh, /20건/);
    assert.match(fresh, /10건/);
    assert.match(fresh, /<progress[^>]*value="80"/);
    assert.match(fresh, /<details class="raw-gtid"/);
    assert.doesNotMatch(fresh, /<details[^>]*open/);
    const expired = await renderToString(
      createSSRApp(Component, { ...props, elapsedMillis: 15000 }),
    );
    assert.doesNotMatch(expired, /<progress/);
    assert.match(expired, /마지막 관측 GTID · 현재 비교 불가/);
    assert.match(expired, /미확인/);
  } finally {
    await server.close();
  }
});
