<script setup lang="ts">
import HelpLabel from "../../../components/HelpLabel.vue";
import type { TopologyNode, TopologyEdge } from "../types";
import {
  metricNumber,
  metricBytes,
  type NodeTelemetry,
} from "../nodeTelemetry";
defineProps<{
  node: TopologyNode | undefined;
  connections: TopologyEdge[];
  metrics?: NodeTelemetry;
  telemetryError?: string;
}>();
</script>
<template>
  <aside class="details" aria-label="선택한 노드 상세">
    <h2>노드 상세</h2>
    <p v-if="!node">연결도에서 노드를 선택하세요.</p>
    <template v-else>
      <strong>{{ node.role }}</strong
      ><code>{{ node.id }}</code>
      <dl>
        <dt>상태</dt>
        <dd>{{ node.status }}</dd>
        <dt>복제 지연</dt>
        <dd>{{ node.lag }}</dd>
        <dt>라우팅</dt>
        <dd>{{ node.routing }}</dd>
        <dt>마지막 헬스 체크</dt>
        <dd>
          {{
            node.observedAt
              ? new Date(node.observedAt).toLocaleString()
              : "기록 없음"
          }}
        </dd>
      </dl>
      <template v-if="node.id !== 'proxy'">
        <h3>부하 관측</h3>
        <dl>
          <dt>
            <HelpLabel
              label="전체 SELECT/s"
              help="MySQL 전체 SELECT 실행 횟수의 초당 증가량입니다. 모니터링 쿼리도 포함하므로 모의 부하가 없어도 0이 아닐 수 있습니다. 사용률이 아닙니다."
            />
          </dt>
          <dd>{{ metricNumber(metrics?.selectPerSecond) }}</dd>
          <dt>연결 수</dt>
          <dd>{{ metricNumber(metrics?.connections, 0) }}</dd>
          <dt>메모리 제한</dt>
          <dd>{{ metricBytes(metrics?.memoryLimitBytes) }}</dd>
          <dt>수집 시각</dt>
          <dd>
            {{
              metrics?.observedAt
                ? new Date(metrics.observedAt).toLocaleTimeString()
                : "미수집 / 만료"
            }}
          </dd>
        </dl>
        <p class="metric-source">CPU: 코어당 100% · Disk: 컨테이너 블록 I/O</p>
        <pre v-if="metrics?.error || telemetryError" class="metric-error">{{
          metrics?.error || telemetryError
        }}</pre>
      </template>
      <h3>연결</h3>
      <ul>
        <li v-for="edge in connections" :key="edge.id">
          {{ edge.label }}: {{ edge.source }} → {{ edge.target }} ·
          {{ edge.active ? "확인됨" : "상태 확인 불가" }}
        </li>
      </ul>
      <p v-if="!connections.length">등록된 연결이 없습니다.</p>
      <template v-if="node.reason">
        <h3>상태 메시지</h3>
        <p>{{ node.reason }}</p>
      </template>
    </template>
  </aside>
</template>
<style scoped>
.details {
  padding: 22px;
  border: 1px solid #dedede;
  border-radius: 12px;
  background: white;
  min-width: 0;
}
h2 {
  margin: 0 0 20px;
  font-size: 17px;
}
h3 {
  font-size: 13px;
  margin: 20px 0 8px;
}
code {
  display: block;
  font-size: 12px;
  margin-top: 6px;
  overflow-wrap: anywhere;
  color: #666666;
}
dl {
  display: grid;
  grid-template-columns: 110px 1fr;
  gap: 14px 10px;
  font-size: 13px;
  margin-top: 24px;
}
dt {
  color: #737373;
}
dd {
  margin: 0;
  overflow-wrap: anywhere;
}
p {
  font-size: 13px;
  line-height: 1.8;
  margin: 0;
  color: #404040;
}
ul {
  padding-left: 16px;
  font-size: 12px;
  line-height: 1.8;
  overflow-wrap: anywhere;
}
.metric-source {
  font-size: 11px;
  color: #777;
  margin-top: 12px;
}
.metric-error {
  font-size: 11px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  color: #b42318;
}
</style>
