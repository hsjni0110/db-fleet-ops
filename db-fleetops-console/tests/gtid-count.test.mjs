import { test } from "node:test";
import assert from "node:assert/strict";
import {
  countGtidTransactions,
  gtidCompletion,
} from "../src/features/cluster-observation/gtidCount.ts";
const uuid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa";
test("겹치는 구간과 여러 UUID를 중복 집계하지 않는다", () => {
  assert.equal(
    countGtidTransactions(
      `${uuid}:1-10:8-12,${uuid}:12-15,bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb:1-2`,
    ),
    17n,
  );
  assert.equal(
    countGtidTransactions(`${uuid}:9007199254740993-9007199254740995`),
    3n,
  );
});
test("비어 있는 집합과 잘못된 형식을 구분한다", () => {
  assert.equal(countGtidTransactions(""), 0n);
  for (const value of [
    null,
    `${uuid}:10-1`,
    `${uuid}:tag:1`,
    `${uuid}:0`,
    "broken",
  ])
    assert.equal(countGtidTransactions(value), null);
});
test("현재 기준의 적용 건수와 비율을 표시하고 미확인·불일치는 계산하지 않는다", () => {
  assert.deepEqual(
    gtidCompletion(`${uuid}:1-1000`, `${uuid}:986-1000`, "", true),
    { total: 1000n, applied: 985n, remaining: 15n, percent: 98.5 },
  );
  assert.equal(gtidCompletion(`${uuid}:1-1000`, "", "", false), null);
  assert.equal(
    gtidCompletion(`${uuid}:1-1000`, "", `${uuid}:1001`, true),
    null,
  );
});
