import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp } from "vue";
import { renderToString } from "vue/server-renderer";

test("부하 카드는 실측값·미수집을 구분하고 노드 UUID를 반복하지 않는다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { metricBytes, metricNumber, selectShare } =
      await server.ssrLoadModule(
        "/src/features/cluster-observation/nodeTelemetry.ts",
      );
    assert.equal(metricNumber(null), "—");
    assert.equal(metricNumber(0), "0");
    assert.equal(metricBytes(1048576), "1 MiB");
    assert.equal(
      selectShare("a", ["a", "b"], {
        a: { selectPerSecond: 60 },
        b: { selectPerSecond: 40 },
      }),
      60,
    );
    assert.equal(
      selectShare("a", ["a", "b"], { a: { selectPerSecond: 60 } }),
      null,
    );
    assert.equal(selectShare("a", ["a"], { a: { selectPerSecond: 0 } }), null);
    const { default: Graph } = await server.ssrLoadModule(
      "/src/features/cluster-observation/components/TopologyGraph.vue",
    );
    const html = await renderToString(
      createSSRApp(Graph, {
        nodes: [
          { id: "proxy", role: "HAProxy" },
          { id: "secret-instance-uuid", role: "Primary", status: "접속 정상" },
        ],
        edges: [],
        selectedId: "secret-instance-uuid",
        telemetry: {
          "secret-instance-uuid": {
            cpuPercent: 82.27,
            memoryBytes: 1048576,
            selectPerSecond: 12.34,
            diskReadBytesPerSecond: 1024,
            diskWriteBytesPerSecond: null,
          },
        },
      }),
    );
    assert.doesNotMatch(html, /secret-instance-uuid/);
    assert.match(html, /82\.3/);
    assert.match(html, /SELECT\/s/);
    assert.match(html, /Disk Read/);
    assert.match(html, /1 KiB/);
    assert.match(html, /—/);
    const { loadStyle, usagePercent, thresholdValid } =
      await server.ssrLoadModule(
        "/src/features/cluster-observation/loadIntensity.ts",
      );
    const threshold = { warning: 70, critical: 90 };
    assert.deepEqual(loadStyle(null, threshold), {});
    assert.deepEqual(loadStyle(10, threshold), {});
    assert.notDeepEqual(loadStyle(75, threshold), loadStyle(90, threshold));
    assert.match(loadStyle(90, threshold)["--load-fill"], /hsl\(0 /);
    assert.deepEqual(loadStyle(100, { warning: null, critical: null }), {});
    assert.equal(usagePercent(512, 1024), 50);
    assert.equal(usagePercent(1, 0), null);
    assert.equal(thresholdValid({ warning: 10, critical: 5 }), false);
  } finally {
    await server.close();
  }
});
