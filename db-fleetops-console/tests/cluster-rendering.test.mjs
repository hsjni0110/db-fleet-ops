import { test } from "node:test";
import assert from "node:assert/strict";
import { createServer } from "vite";
import { createSSRApp } from "vue";
import { renderToString } from "vue/server-renderer";

test("연결도와 전환 근거를 실제 Vue 템플릿으로 렌더링한다", async () => {
  const server = await createServer({
    root: new URL("..", import.meta.url).pathname,
    server: { middlewareMode: true, hmr: false, ws: false },
    appType: "custom",
  });
  try {
    const { default: component } = await server.ssrLoadModule(
      "/src/features/cluster-observation/ClusterObservation.vue",
    );
    const { default: events } = await server.ssrLoadModule(
      "/src/features/cluster-observation/components/TransitionEvents.vue",
    );
    function renderEvents(input) {
      return renderToString(
        createSSRApp(events, {
          available: input.ha !== null,
          transitions: input.ha?.transitions ?? [],
          selectedId: input.selectedTransitionId,
          timeline: input.timeline,
          loading: input.timelineLoading,
          error: input.timelineError,
        }),
      );
    }
    const fixture = await server.ssrLoadModule(
      "/tests/observation-fixtures.ts",
    );
    const props = {
      ...fixture,
      stale: false,
      receivedAt: Date.now(),
      elapsedMillis: 0,
      selectedTransitionId: "transition-1",
      timelineLoading: false,
      timelineError: "",
    };
    const topology = await renderToString(createSSRApp(component, props));
    const logs = await renderEvents(props);
    assert.doesNotMatch(topology, /전환 로그 검색/);
    assert.doesNotMatch(logs, /id="topology-heading"/);
    assert.match(logs, /aria-label="Agent 설명"/);
    assert.match(logs, /aria-label="Controller 설명"/);
    assert.match(logs, /기존 Primary 쓰기 차단/);
    assert.match(logs, /서비스 경유 쓰기 검증/);
    const html = topology + logs;
    assert.match(html, /토폴로지/);
    assert.doesNotMatch(
      html,
      /동일 Docker 호스트|단일 Docker 호스트|Primary 직접 접속|Agent 내부 접속|성공 \d+회/,
    );
    assert.match(html, /aria-label="전환 단계"/);
    assert.match(html, /승격 대상/);
    assert.doesNotMatch(html, /aria-label="GTID 복제 진행"/);
    assert.match(html, /aria-pressed="true"/);
    assert.match(html, /SOURCE_FENCED|Primary Fencing 완료/);
    assert.match(html, /전환 로그 검색/);
    assert.match(html, /선택한 로그 상세/);
    assert.match(html, /전환 결과 근거/);
    assert.doesNotMatch(
      html,
      /왜 요청됐나|단계별 실행 결과|전환 이벤트 상세|<details class="event-details"/,
    );
    assert.match(html, /연결/);
    assert.doesNotMatch(html, /자동 HA 켜기|Primary 전환<\/button>/);
    const blocked = await renderEvents({
      ...props,
      ha: {
        ...fixture.ha,
        transitions: [
          {
            ...fixture.ha.transitions[0],
            state: "BLOCKED",
            mutationStarted: false,
            serviceRestored: false,
            strategy: "LOSSLESS",
            reason: "원본 또는 후보 실행 상태 미확인",
          },
        ],
      },
      timeline: { ...fixture.timeline, events: [] },
    });
    assert.doesNotMatch(blocked, /class="run-summary"|class="run-message"/);
    assert.match(blocked, /mutationStarted/);
    assert.match(blocked, /기록된 이벤트가 없습니다/);
    assert.doesNotMatch(blocked, /<pre|생성·GTID 검증 로그|원본 종료 때문에/);
    const expired = await renderToString(
      createSSRApp(component, { ...props, stale: true }),
    );
    assert.doesNotMatch(expired, /class="node healthy/);
    assert.match(expired, /상태 확인 불가/);
    const failed = await renderEvents({
      ...props,
      timeline: null,
      timelineError: "접속 실패",
    });
    assert.match(failed, /전환 기록 조회 실패/);
    assert.doesNotMatch(failed, /class="point"/);
    const unavailable = await renderEvents({
      ...props,
      ha: null,
      timeline: null,
    });
    assert.match(unavailable, /전환 이력을 조회할 수 없습니다/);
    assert.doesNotMatch(unavailable, /전환 이력이 없습니다/);
    const disabled = await renderToString(
      createSSRApp(component, {
        ...props,
        ha: {
          ...fixture.ha,
          policy: { ...fixture.ha.policy, enabled: false },
          assessment: { ...fixture.ha.assessment, state: "CONFIRMED" },
        },
      }),
    );
    assert.match(disabled, /장애를 감지해도 자동 전환하지 않습니다/);
  } finally {
    await server.close();
  }
});
