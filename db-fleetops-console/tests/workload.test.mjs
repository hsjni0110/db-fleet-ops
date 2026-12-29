import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { createServer } from "vite";
import { createSSRApp, createRenderer, h } from "vue";
import { renderToString } from "vue/server-renderer";

const root = new URL("..", import.meta.url).pathname;
const column = (extra = "", dataType = "bigint") => ({
  name: "id",
  dataType,
  columnType: dataType,
  extra,
  nullable: false,
  defaultValue: null,
});
const schema = {
  databaseName: "db",
  tableName: "t",
  engine: "InnoDB",
  fingerprint: "fp",
  columns: [column()],
  foreignKeys: [],
  indexes: [],
  checks: [],
  triggers: [],
  blockedReasons: [],
};
const workload = (overrides = {}) => ({
  id: "preview",
  clusterId: "cluster",
  jobId: 1,
  kind: "PREVIEW",
  state: "SUCCEEDED",
  runtimeStopped: true,
  stopRequested: false,
  spec: { databaseName: "db", tableName: "t" },
  result: { schema, rows: [] },
  ...overrides,
});
const deferred = () => {
  let resolve;
  const promise = new Promise((r) => {
    resolve = r;
  });
  return { promise, resolve };
};

test("workload form, asynchronous requests, actual Vue rendering and HTTP contract", async (t) => {
  const server = await createServer({
    root,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const form = await server.ssrLoadModule(
      "/src/features/workload/workloadForm.ts",
    );
    const { useWorkload } = await server.ssrLoadModule(
      "/src/features/workload/useWorkload.ts",
    );
    const apps = [];
    const renderer = createRenderer({
      createElement: () => ({}),
      createText: () => ({}),
      createComment: () => ({}),
      setText() {},
      setElementText() {},
      parentNode: () => null,
      nextSibling: () => null,
      insert() {},
      remove() {},
      patchProp() {},
    });
    async function controller(api, clusterLoader) {
      let state;
      const app = renderer.createApp({
        setup() {
          state = useWorkload(api, async () => [], clusterLoader);
          return () => h("div");
        },
      });
      app.mount({});
      apps.push(app);
      return state;
    }
    await t.test(
      "generated exclusions preserve DEFAULT_GENERATED and exclude FK columns",
      () => {
        assert.equal(form.isGenerated(column("DEFAULT_GENERATED")), false);
        for (const extra of [
          "auto_increment",
          "STORED GENERATED",
          "VIRTUAL GENERATED",
        ])
          assert.equal(form.isGenerated(column(extra)), true);
        assert.equal(
          form.editableColumns({
            ...schema,
            foreignKeys: [{ columns: ["id"] }],
          }).length,
          0,
        );
        assert.deepEqual(
          form.selectableDatabases([
            "db",
            "mysql",
            "sys",
            "information_schema",
            "performance_schema",
          ]),
          ["db"],
        );
      },
    );
    await t.test("numeric strings and FK tuple precision remain exact", () => {
      const exact = "18446744073709551615";
      assert.deepEqual(
        form.parseTuples(`[["${exact}","0.1234567890123456789"]]`, 2),
        [[exact, "0.1234567890123456789"]],
      );
      assert.throws(() => form.parseTuples("[[123]]", 1));
      assert.throws(() => form.parseTuples('[["x"]]', 2));
      assert.ok(form.ruleKinds(column("", "decimal")).includes("DECIMAL"));
    });
    await t.test(
      "target change discards delayed metadata and preview responses",
      async () => {
        const request = deferred();
        const c = await controller({ inspect: () => request.promise });
        c.clusterId.value = "old";
        const pending = c.inspect();
        c.clusterId.value = "new";
        request.resolve(
          workload({ kind: "INSPECT", result: { databases: ["old-db"] } }),
        );
        await pending;
        assert.deepEqual(c.databases.value, []);
        assert.equal(c.inspection.value, null);
        const p = deferred();
        const d = await controller({ preview: () => p.promise });
        d.clusterId.value = "cluster";
        d.databaseName.value = "db";
        d.tableName.value = "t";
        d.schema.value = schema;
        const previewPending = d.makePreview();
        d.tableName.value = "other";
        p.resolve(workload());
        await previewPending;
        assert.equal(d.preview.value, null);
        assert.equal(d.ready.value, false);
      },
    );
    await t.test(
      "rule/options edits invalidate bound preview; submitted decimals stay strings",
      async () => {
        let payload;
        const c = await controller({
          preview: async (_cluster, spec) => {
            payload = spec;
            return workload();
          },
        });
        c.clusterId.value = "cluster";
        c.databaseName.value = "db";
        c.tableName.value = "t";
        c.schema.value = schema;
        c.rules.value = [
          { column: "id", kind: "CONSTANT", value: "18446744073709551615" },
        ];
        await c.makePreview();
        assert.equal(payload.rules[0].value, "18446744073709551615");
        assert.ok(c.preview.value);
        c.options.tps = 2;
        assert.equal(c.preview.value, null);
        await c.makePreview();
        c.rules.value[0].value = "0.1234567890123456789";
        assert.equal(c.preview.value, null);
      },
    );
    await t.test(
      "completed but unknown execution releases runtime, missing metrics remain unknown",
      () => {
        assert.equal(
          form.activeRuntime(
            workload({ state: "REQUIRES_INSPECTION", runtimeStopped: true }),
          ),
          false,
        );
        assert.equal(
          form.needsPoll(
            workload({ state: "REQUIRES_INSPECTION", runtimeStopped: false }),
          ),
          true,
        );
        assert.equal(form.metric(undefined), "미기록");
        assert.equal(form.metric(null), "미기록");
        assert.equal(form.metric(0), "0");
        assert.equal(form.canStart(workload(), "cluster", "db", "t"), true);
        assert.equal(
          form.canStart(workload(), "cluster", "db", "other"),
          false,
        );
        assert.equal(
          form.canStart(
            workload({ result: { schema, blockedReasons: ["permission"] } }),
            "cluster",
            "db",
            "t",
          ),
          false,
        );
      },
    );
    await t.test(
      "lost start response retries same UUID and preview; no fresh execution",
      async () => {
        const calls = [];
        const c = await controller({
          list: async () => [],
          start: async (...args) => {
            calls.push(args);
            if (calls.length === 1) throw new Error("timeout");
            return workload({
              kind: "RUN",
              state: "RUNNING",
              runtimeStopped: false,
            });
          },
        });
        await c.refresh();
        c.clusterId.value = "cluster";
        c.databaseName.value = "db";
        c.tableName.value = "t";
        c.preview.value = workload();
        c.confirmed.value = true;
        assert.equal(c.ready.value, true);
        await c.start();
        assert.equal(c.unresolvedStart.value, true);
        assert.equal(c.locked.value, true);
        await c.start();
        assert.deepEqual(calls[0], calls[1]);
        assert.equal(c.unresolvedStart.value, false);
        assert.equal(c.history.value[0].kind, "RUN");
        assert.equal(c.ready.value, false);
      },
    );
    await t.test(
      "formats measurements without changing raw results and explains historical failures",
      async () => {
        const { formatMetric } = await server.ssrLoadModule(
          "/src/features/workload/workloadPresentation.ts",
        );
        assert.equal(formatMetric(99.96378934560754, true), "99.96");
        assert.equal(formatMetric(30.000863509, true), "30.00");
        assert.equal(formatMetric(2999), "2,999");
        assert.equal(formatMetric(NaN), "미기록");
        assert.equal(formatMetric(0), "0");
        const { default: Result } = await server.ssrLoadModule(
          "/src/features/workload/WorkloadResult.vue",
        );
        const result = {
          actualTps: 99.96378934560754,
          elapsedSeconds: 30.000863509,
          failed: 1,
          committed: 2999,
          errors: { MYSQL_1062: 1 },
          complete: true,
        };
        const app = createSSRApp(Result, {
          workload: workload({ kind: "RUN", result }),
        });
        app.component("RouterLink", {
          setup:
            (_p, { slots }) =>
            () =>
              h("a", slots.default?.()),
        });
        const html = await renderToString(app);
        assert.match(html, />99.96</);
        assert.match(html, />30.00</);
        assert.match(html, /완료 · 실패 포함/);
        assert.match(html, /MYSQL_1062/);
        assert.match(html, /오류 원문 미수집/);
        assert.equal(result.actualTps, 99.96378934560754);
        const detailed = createSSRApp(Result, {
          workload: workload({
            kind: "RUN",
            result: {
              ...result,
              errorSamples: [
                {
                  code: "MYSQL_1062",
                  phase: "INSERT",
                  requestNumber: 7,
                  key: "lesson_orders.PRIMARY",
                  sqlState: "23000",
                  message:
                    "Error 1062: Duplicate entry <script> for key lesson_orders.PRIMARY",
                },
              ],
            },
          }),
        });
        detailed.component("RouterLink", {
          setup:
            (_p, { slots }) =>
            () =>
              h("a", slots.default?.()),
        });
        const detailedHtml = await renderToString(detailed);
        assert.match(detailedHtml, /lesson_orders.PRIMARY/);
        assert.match(detailedHtml, /요청 7/);
        assert.doesNotMatch(detailedHtml, /오류 원문 미수집/);
        assert.match(detailedHtml, /Duplicate entry &lt;script&gt;/);
        assert.doesNotMatch(detailedHtml, /<script>/);
      },
    );
    await t.test(
      "RUN renderer distinguishes complete, failed, unknown and absent measurements",
      async () => {
        const { default: component } = await server.ssrLoadModule(
          "/src/features/workload/WorkloadResult.vue",
        );
        const render = (w) => {
          const app = createSSRApp(component, { workload: w });
          app.component("RouterLink", {
            props: ["to"],
            setup:
              (_p, { slots }) =>
              () =>
                h("a", slots.default?.()),
          });
          return renderToString(app);
        };
        const html = await render(
          workload({
            kind: "RUN",
            result: { committed: 8, failed: 2, unknown: 1, complete: true },
          }),
        );
        assert.match(html, /완료/);
        assert.match(html, /실패/);
        assert.match(html, /결과 미확정/);
        assert.match(html, /미기록/);
        assert.match(html, /자동 재실행하지 않습니다/);
        assert.doesNotMatch(html, /새 요청 중지/);
        const running = await render(
          workload({
            kind: "RUN",
            state: "REQUIRES_INSPECTION",
            runtimeStopped: false,
            result: null,
          }),
        );
        assert.match(running, /종료 미확인/);
        assert.match(running, /새 요청 중지/);
        assert.match(running, /집계: 미확인/);
      },
    );
    await t.test(
      "HTTP endpoints use canonical UUID request IDs and exact preview binding",
      async () => {
        const { http } = await server.ssrLoadModule("/src/api/http.ts");
        const { workloadApi } = await server.ssrLoadModule(
          "/src/features/workload/api.ts",
        );
        const calls = [];
        http.defaults.adapter = async (config) => {
          calls.push(config);
          return {
            data: workload(),
            status: 200,
            statusText: "OK",
            headers: {},
            config,
          };
        };
        await workloadApi.inspect("cluster", {});
        await workloadApi.preview("cluster", {
          rules: [
            { column: "n", kind: "CONSTANT", value: "18446744073709551615" },
          ],
        });
        const id = crypto.randomUUID();
        await workloadApi.start("bound-preview", id);
        await workloadApi.stop("run");
        for (const call of calls.slice(0, 3))
          assert.match(
            JSON.parse(call.data).requestId,
            /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/,
          );
        assert.equal(
          JSON.parse(calls[1].data).spec.rules[0].value,
          "18446744073709551615",
        );
        assert.deepEqual(JSON.parse(calls[2].data), {
          requestId: id,
          previewId: "bound-preview",
        });
        assert.equal(calls[3].url, "/api/workloads/run/stop");
      },
    );
    await t.test(
      "recorded local API metadata renders and flows through inspection",
      async () => {
        const fixture = JSON.parse(
          readFileSync(
            new URL("./workload-local-schema.json", import.meta.url),
            "utf8",
          ),
        );
        const { default: component } = await server.ssrLoadModule(
          "/src/features/workload/WorkloadSchema.vue",
        );
        const html = await renderToString(
          createSSRApp(component, { schema: fixture.result.schema }),
        );
        for (const reason of fixture.result.schema.blockedReasons)
          assert.ok(html.includes(reason));
        assert.equal(
          form.canStart(
            workload({ result: { schema: fixture.result.schema } }),
            "cluster",
            "db",
            "t",
          ),
          false,
        );
        assert.match(html, /InnoDB/);
        assert.match(html, /fingerprint/);
        for (const col of fixture.result.schema.columns)
          assert.ok(html.includes(col.name));
        const c = await controller({ inspect: async () => fixture });
        c.clusterId.value = fixture.clusterId;
        c.databaseName.value = fixture.spec.databaseName;
        c.tableName.value = fixture.spec.tableName;
        await c.inspect();
        assert.equal(
          c.schema.value.fingerprint,
          fixture.result.schema.fingerprint,
        );
        assert.equal(c.busy.value, false);
      },
    );
    await t.test(
      "SELECT preview preserves SQL and destination without INSERT schema",
      async () => {
        let payload;
        const c = await controller({
          preview: async (_id, spec) => {
            payload = spec;
            return workload({
              spec,
              result: { blockedReasons: [], sql: spec.query },
            });
          },
        });
        c.operation.value = "SELECT";
        c.clusterId.value = "cluster";
        c.target.value = "READ_ENDPOINT";
        c.databaseName.value = "db";
        c.query.value = "SELECT COUNT(*) FROM orders";
        await c.makePreview();
        assert.equal(payload.operation, "SELECT");
        assert.equal(payload.target, "READ_ENDPOINT");
        assert.equal(payload.query, "SELECT COUNT(*) FROM orders");
        assert.equal(payload.fingerprint, undefined);
        assert.ok(c.preview.value);
        c.query.value = "SELECT * FROM orders";
        assert.equal(c.preview.value, null);
      },
    );
    await t.test(
      "SELECT results show reads and QPS instead of insert commits",
      async () => {
        const { default: Result } = await server.ssrLoadModule(
          "/src/features/workload/WorkloadResult.vue",
        );
        const app = createSSRApp(Result, {
          workload: workload({
            kind: "RUN",
            spec: {
              operation: "SELECT",
              databaseName: "db",
              query: "SELECT * FROM orders",
              target: "READ_ENDPOINT",
            },
            result: {
              completedQueries: 4,
              readRows: 40000,
              readBytes: 1280000,
              actualQps: 3.999,
              errors: {},
            },
          }),
        });
        app.component("RouterLink", {
          setup:
            (_p, { slots }) =>
            () =>
              h("a", slots.default?.()),
        });
        const html = await renderToString(app);
        assert.match(html, /실제 QPS/);
        assert.match(html, /40,000/);
        assert.match(html, /조회 완료/);
        assert.doesNotMatch(html, /삽입 행|커밋 확정/);
      },
    );
    await t.test(
      "target selections automatically load databases, tables and schema without execution",
      async () => {
        const calls = [];
        const c = await controller(
          {
            list: async () => [],
            inspect: async (id, spec) => {
              calls.push({ id, ...spec });
              return workload({
                kind: "INSPECT",
                spec,
                result: !spec.databaseName
                  ? { databases: ["db"] }
                  : !spec.tableName
                    ? { tables: [{ name: "t", engine: "InnoDB" }] }
                    : { schema },
              });
            },
          },
          async () => [{ clusterId: "cluster", primaryDatabaseId: 8 }],
        );
        await c.initialize();
        await new Promise((resolve) => setTimeout(resolve, 350));
        assert.deepEqual(c.databases.value, ["db"]);
        c.databaseName.value = "db";
        await new Promise((resolve) => setTimeout(resolve, 350));
        assert.equal(c.tables.value[0].name, "t");
        c.tableName.value = "t";
        await new Promise((resolve) => setTimeout(resolve, 350));
        assert.equal(c.schema.value.fingerprint, "fp");
        assert.equal(c.inspecting.value, false);
        assert.equal(calls.length, 3);
        assert.equal(c.preview.value, null);
        assert.equal(c.confirmed.value, false);
      },
    );
    await t.test(
      "history renders only one page and keeps active runs outside pagination",
      async () => {
        const { default: History } = await server.ssrLoadModule(
          "/src/features/workload/WorkloadHistory.vue",
        );
        const rows = Array.from({ length: 25 }, (_, i) =>
          workload({
            id: `run-${i}`,
            kind: "RUN",
            createdAt: new Date(1760000000000 + i * 1000).toISOString(),
            spec: { operation: "SELECT", databaseName: `database_${i}` },
            result: { actualQps: 12.345, failed: 0 },
          }),
        );
        rows.push(
          workload({
            id: "active-run",
            kind: "RUN",
            state: "RUNNING",
            runtimeStopped: false,
            createdAt: new Date().toISOString(),
            spec: { operation: "SELECT", databaseName: "active_database" },
            result: {},
          }),
        );
        const app = createSSRApp(History, {
          history: rows,
          clusterId: "cluster",
        });
        app.component("RouterLink", {
          setup:
            (_p, { slots }) =>
            () =>
              h("a", slots.default?.()),
        });
        const html = await renderToString(app);
        assert.equal(
          (
            html.match(/<tbody\b[^>]*>[\s\S]*?<\/tbody>/)?.[0].match(/<tr/g) ??
            []
          ).length,
          8,
        );
        assert.match(html, /1 \/ 4/);
        assert.match(html, /active_database/);
        assert.doesNotMatch(html, /database_0</);
        assert.match(html, /12.35/);
        assert.equal((html.match(/class="run-result"/g) ?? []).length, 1);
      },
    );
    for (const app of apps) app.unmount();
  } finally {
    await server.close();
  }
});
