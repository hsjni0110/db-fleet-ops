import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";

test("작업 이력은 최신순으로 정렬하고 DB 이름·오류·유형·상태로 검색한다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { filterJobHistory } = await server.ssrLoadModule(
      "/src/features/operation-jobs/jobHistory.ts",
    );
    const base = {
      targetDatabaseId: 8,
      requestedBy: "operator",
      jobType: "BACKUP",
      status: "FAILED",
      resultMessage: "ERROR 1044 Access denied",
    };
    const jobs = [
      { ...base, jobId: 1, createdAt: "2026-12-29T01:00:00" },
      { ...base, jobId: 3, createdAt: "2026-12-29T02:00:00" },
      {
        ...base,
        jobId: 2,
        createdAt: "2026-12-29T02:00:00",
        status: "SUCCEEDED",
        resultMessage: null,
      },
    ];
    const dbs = [{ id: 8, name: "orders" }];
    assert.deepEqual(
      filterJobHistory(jobs, dbs, "", "", "").map((row) => row.jobId),
      [3, 2, 1],
    );
    assert.deepEqual(
      filterJobHistory(jobs, dbs, "orders 1044", "BACKUP", "FAILED").map(
        (row) => row.jobId,
      ),
      [3, 1],
    );
    assert.equal(
      filterJobHistory(jobs, dbs, "orders", "RECOVERY", "").length,
      0,
    );
    assert.equal(jobs[0].jobId, 1);
  } finally {
    await server.close();
  }
});
