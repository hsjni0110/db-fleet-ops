import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp } from "vue";
import { createRouter, createMemoryHistory } from "vue-router";
import { renderToString } from "vue/server-renderer";

test("사이드바는 현재 그룹을 펼치고 클러스터 하위 링크에 선택을 유지한다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { default: Sidebar } = await server.ssrLoadModule(
      "/src/components/AppSidebar.vue",
    );
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: "/:pathMatch(.*)*", component: { template: "<div />" } },
      ],
    });
    await router.push("/clusters/topology?clusterId=chosen-cluster");
    await router.isReady();
    const app = createSSRApp(Sidebar);
    app.use(router);
    app.component("el-icon", { template: "<span><slot /></span>" });
    const html = await renderToString(app);
    assert.match(html, /aria-expanded="true" aria-controls="nav-clusters"/);
    assert.match(
      html,
      /aria-expanded="false" aria-controls="nav-verifications"/,
    );
    for (const section of ["ha", "scaling", "topology", "transitions"]) {
      assert.match(
        html,
        new RegExp(`href="/clusters/${section}\\?clusterId=chosen-cluster"`),
      );
    }
    await router.push("/verifications/recovery");
    const verification = await renderToString(app);
    assert.match(
      verification,
      /aria-expanded="true" aria-controls="nav-verifications"/,
    );
    assert.match(
      verification,
      /aria-expanded="false" aria-controls="nav-clusters"/,
    );
  } finally {
    await server.close();
  }
});
