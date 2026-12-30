import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp, h } from "vue";
import { renderToString } from "vue/server-renderer";

test("Auto Scaling은 Primary를 제외하고 Replica 상태와 설정을 구분한다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { default: Panel } = await server.ssrLoadModule(
      "/src/features/read-scaling/AutoScalingPanel.vue",
    );
    const props = {
      cluster: {
        primaryInstanceId: "primary-secret",
        minimumReplicas: 1,
        maximumReplicas: 2,
      },
      scaling: {
        enabled: false,
        ready: 1,
        allocated: 1,
        target: 1,
        scaleOutCpuPercent: 70,
        scaleInCpuPercent: 25,
        scaleOutDiskReadMiB: 0,
        outSeconds: 60,
        inSeconds: 600,
        cooldownSeconds: 300,
        sample: null,
        reason: "자동 확장이 비활성 상태입니다.",
      },
      replicas: [
        { instanceId: "primary-secret", state: "PRIMARY", observation: {} },
        {
          instanceId: "replica-secret",
          state: "READY",
          eligible: true,
          observationFresh: true,
          observation: { lagSeconds: 0 },
          jobId: 10,
        },
      ],
      stale: false,
      metricStale: true,
      busy: false,
    };
    async function render(overrides = {}) {
      const app = createSSRApp(Panel, { ...props, ...overrides });
      app.component("el-button", {
        props: ["disabled"],
        setup:
          (p, { slots }) =>
          () =>
            h("button", { disabled: p.disabled }, slots.default?.()),
      });
      app.component("router-link", {
        props: ["to"],
        setup:
          (p, { slots }) =>
          () =>
            h("a", { href: p.to }, slots.default?.()),
      });
      return renderToString(app);
    }
    const html = await render();
    assert.match(html, /Auto Scaling/);
    assert.doesNotMatch(html, /현재 판단|자동 확장이 비활성 상태입니다/);
    assert.match(html, /할당된 Replica/);
    assert.match(html, /aria-label="증설 CPU \(%\) 설명"/);
    assert.match(html, /role="tooltip"/);
    assert.match(html, /Replica 1/);
    assert.doesNotMatch(html, /Replica 2|primary-secret|replica-secret/);
    assert.match(html, /사용 안 함/);
    assert.doesNotMatch(html, /메트릭 API 토큰|메트릭 수집기 ID|목표 p95/);
    assert.match(html, /수신 없음/);
    assert.match(html, /0초/);
    assert.match(html, /<button[^>]*disabled[^>]*>제거/);
    const stale = await render({ stale: true });
    assert.match(stale, /마지막 수집값/);
    assert.match(stale, /확인 불가/);
    assert.match(stale, /<button[^>]*disabled[^>]*>Switchover/);
    const full = await render({ scaling: { ...props.scaling, allocated: 2 } });
    assert.match(full, /<button[^>]*disabled[^>]*>Replica 추가/);
  } finally {
    await server.close();
  }
});
