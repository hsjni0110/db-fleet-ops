import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp } from "vue";
import { renderToString } from "vue/server-renderer";
const root = new URL("..", import.meta.url).pathname;
const column = (name, dataType) => ({ name, dataType, columnType: dataType });
const schema = {
  databaseName: "db`quoted",
  tableName: "orders",
  columns: [
    column("id", "bigint"),
    column("created_at", "datetime"),
    column("status", "varchar"),
    column("amount", "decimal"),
  ],
  indexes: [{ name: "PRIMARY", columns: ["id"], unique: true }],
  foreignKeys: [],
  checks: [],
  triggers: [],
  blockedReasons: [],
};
const draft = {
  column: "id",
  pattern: "range",
  projection: ["id", "amount"],
  lower: "9007199254740993.01",
  upper: "9007199254740993.02",
  direction: "ASC",
  aggregate: "COUNT",
  aggregateColumn: "amount",
  limit: 100000,
};
test("컬럼 기반 SELECT 생성과 편집 보호", async (t) => {
  const server = await createServer({
    root,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { buildSelect, suggestedPattern } = await server.ssrLoadModule(
      "/src/features/workload/selectBuilder.ts",
    );
    await t.test("숫자 정밀도와 식별자 이스케이프를 보존한다", () => {
      const sql = buildSelect(schema, draft);
      assert.match(sql, /`db``quoted`\.`orders`/);
      assert.match(sql, />= 9007199254740993\.01/);
      assert.match(sql, /< 9007199254740993\.02/);
      assert.throws(
        () => buildSelect(schema, { ...draft, lower: "2", upper: "1" }),
        /커야/,
      );
      assert.throws(
        () => buildSelect(schema, { ...draft, upper: "2; DROP TABLE orders" }),
        /숫자/,
      );
      assert.throws(
        () => buildSelect(schema, { ...draft, projection: ["missing"] }),
        /반환할 컬럼/,
      );
      assert.throws(
        () => buildSelect(schema, { ...draft, limit: Infinity }),
        /반환 행/,
      );
    });
    await t.test("기간은 종료 미포함이며 잘못된 날짜를 거절한다", () => {
      const sql = buildSelect(schema, {
        ...draft,
        column: "created_at",
        pattern: "period",
        lower: "2026-12-01T00:00",
        upper: "2027-01-01T00:00",
      });
      assert.match(sql, /`created_at` < '2027-01-01 00:00'/);
      assert.match(sql, /ORDER BY `created_at` ASC, `id` ASC/);
      assert.throws(
        () =>
          buildSelect(schema, {
            ...draft,
            column: "created_at",
            pattern: "period",
            lower: "2026-02-30T00:00",
            upper: "2027-01-01T00:00",
          }),
        /날짜/,
      );
      assert.equal(suggestedPattern(schema.columns[1]), "period");
    });
    await t.test(
      "집계는 선택한 숫자 컬럼만 사용하고 직접 편집과 분리한다",
      () => {
        const sql = buildSelect(schema, {
          ...draft,
          column: "status",
          pattern: "group",
          aggregate: "SUM",
        });
        assert.match(sql, /SELECT `status`, SUM\(`amount`\)/);
        assert.match(sql, /GROUP BY `status`/);
        assert.throws(
          () =>
            buildSelect(schema, {
              ...draft,
              column: "status",
              pattern: "group",
              aggregate: "SUM",
              aggregateColumn: "status",
            }),
          /숫자 컬럼/,
        );
        assert.equal(suggestedPattern(schema.columns[2]), "group");
      },
    );
    const { default: Builder } = await server.ssrLoadModule(
      "/src/features/workload/SelectQueryBuilder.vue",
    );
    await t.test(
      "초기 렌더링은 직접 작성한 SQL을 덮어쓰지 않는다",
      async () => {
        const events = [];
        const html = await renderToString(
          createSSRApp(Builder, {
            schema,
            sql: "SELECT 42",
            onApply: (q) => events.push(q),
          }),
        );
        assert.deepEqual(events, []);
        assert.match(html, /컬럼으로 쿼리 만들기/);
        assert.match(html, /기간 조회/);
        assert.match(html, /반환 컬럼/);
        assert.match(html, /INDEX/);
      },
    );
    await t.test(
      "실행 계획은 추정 행·인덱스·정렬을 원문 기준으로 표시한다",
      async () => {
        const { default: Explain } = await server.ssrLoadModule(
          "/src/features/workload/SelectExplain.vue",
        );
        const html = await renderToString(
          createSSRApp(Explain, {
            plan: [
              {
                table: "orders",
                type: "range",
                key: "idx_created",
                rows: "123456",
                Extra: "Using filesort",
              },
            ],
          }),
        );
        assert.match(html, /추정값/);
        assert.match(html, /idx_created/);
        assert.match(html, /123456/);
        assert.match(html, /filesort/);
      },
    );
  } finally {
    await server.close();
  }
});
