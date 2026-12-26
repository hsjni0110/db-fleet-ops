import { test } from "node:test";
import assert from "node:assert/strict";
import {
  policyDraft,
  policyRequest,
  policyValidationError,
} from "../src/features/ha-policy/haPolicyForm.ts";

test("생성 시 자동 전환을 켜거나 데이터 유실에 대신 동의하지 않는다", () => {
  const policy = policyDraft();
  assert.equal(policy.enabled, false);
  assert.equal(policy.strategy, "LOSSLESS");
  assert.equal(policy.dataLossAccepted, false);
  assert.equal(policy.expectedPolicyVersion, undefined);
});
test("가용성 우선 전략은 자동 전환 비활성 상태에서도 명시적 동의가 필요하다", () => {
  const policy = { ...policyDraft(), strategy: "BEST_EFFORT" };
  assert.throws(() => policyRequest(policy), /동의/);
  assert.equal(
    policyRequest({ ...policy, dataLossAccepted: true }).dataLossAccepted,
    true,
  );
});
test("수정은 편집 시작 버전을 유지하며 무손실 전략으로 바꾸면 동의를 제거한다", () => {
  const stored = {
    ...policyDraft(),
    strategy: "BEST_EFFORT",
    dataLossAccepted: true,
    enabled: true,
    version: 7,
  };
  const draft = policyDraft(stored);
  stored.version = 8;
  const request = policyRequest({ ...draft, strategy: "LOSSLESS" });
  assert.equal(request.expectedPolicyVersion, 7);
  assert.equal(request.dataLossAccepted, false);
  assert.equal(request.enabled, true);
});
test("유효하지 않은 헬스 체크 조건은 저장하지 않는다", () => {
  for (const patch of [
    { intervalMillis: 0 },
    { sqlTimeoutMillis: 2000 },
    { freshnessMillis: 1000 },
    { failureThreshold: 0 },
    { recoveryThreshold: 65 },
    { intervalMillis: NaN },
  ])
    assert.notEqual(policyValidationError({ ...policyDraft(), ...patch }), "");
});

test("공통 설정 폼은 전략과 데이터 유실 동의를 함께 표시한다", async () => {
  const { createServer } = await import("vite");
  const { createSSRApp } = await import("vue");
  const { renderToString } = await import("vue/server-renderer");
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { default: Form } = await server.ssrLoadModule(
      "/src/features/ha-policy/HAPolicyForm.vue",
    );
    const html = await renderToString(
      createSSRApp(Form, {
        modelValue: { ...policyDraft(), strategy: "BEST_EFFORT" },
        failureConfirmed: true,
      }),
    );
    assert.match(html, /무손실 우선/);
    assert.match(html, /가용성 우선/);
    assert.match(html, /데이터 유실 가능성을 이해하고 동의합니다/);
    assert.match(html, /현재 장애가 감지/);
  } finally {
    await server.close();
  }
});
