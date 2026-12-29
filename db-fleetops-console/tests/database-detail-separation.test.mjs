import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp, h } from "vue";
import { renderToString } from "vue/server-renderer";
import { createRouter, createMemoryHistory } from "vue-router";

test("DB 상세 기본 화면은 분석·구축·백업 패널을 실행하지 않는다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { http } = await server.ssrLoadModule("/src/api/http.ts");
    const requests = [];
    http.defaults.adapter = async (config) => {
      requests.push(config.url);
      return {
        data: { id: 8, name: "orders", engine: "MYSQL", status: "ACTIVE" },
        status: 200,
        statusText: "OK",
        headers: {},
        config,
      };
    };
    const { default: Detail } = await server.ssrLoadModule(
      "/src/pages/DatabaseDetailPage.vue",
    );
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [{ path: "/databases/:databaseId", component: Detail }],
    });
    await router.push("/databases/8");
    const app = createSSRApp(Detail);
    app.component("el-table", { render: () => null });
    for (const name of ["el-tabs", "el-tab-pane"]) {
      app.component(name, {
        setup:
          (_, { attrs, slots }) =>
          () =>
            h("div", attrs, slots.default?.()),
      });
    }
    app.use(router);
    app.config.warnHandler = () => {};
    const html = await renderToString(app);
    await new Promise((resolve) => setTimeout(resolve, 0));
    assert.deepEqual(requests, ["/api/v1/database-instances/8"]);
    assert.match(html, /label="기본정보"/);
    assert.match(html, /label="연결\/서버 정보"/);
    assert.match(html, /label="세션"/);
    assert.match(html, /label="백업 설정"/);
    assert.doesNotMatch(
      html,
      /FleetOps 관리형 DB|장기 실행 트랜잭션|Slow Query 분석|정기 백업·Binlog 보호/,
    );
    const { default: Analysis } = await server.ssrLoadModule(
      "/src/pages/QueryAnalysisPage.vue",
    );
    const analysis = createSSRApp(Analysis);
    analysis.component("el-select", {
      setup:
        (_, { attrs }) =>
        () =>
          h("select", attrs),
    });
    analysis.use(router);
    analysis.config.warnHandler = () => {};
    const selection = await renderToString(analysis);
    assert.match(selection, /분석할 데이터베이스/);
    assert.doesNotMatch(selection, /class="investigation"/);
  } finally {
    await server.close();
  }
});
