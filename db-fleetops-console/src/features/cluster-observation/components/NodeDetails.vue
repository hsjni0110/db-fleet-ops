<script setup lang="ts">
import type { TopologyNode, TopologyEdge } from "../types";
defineProps<{ node: TopologyNode | undefined; connections: TopologyEdge[] }>();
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
  border: 1px solid #d9e1ea;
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
  color: #526174;
}
dl {
  display: grid;
  grid-template-columns: 110px 1fr;
  gap: 14px 10px;
  font-size: 13px;
  margin-top: 24px;
}
dt {
  color: #64748b;
}
dd {
  margin: 0;
  overflow-wrap: anywhere;
}
p {
  font-size: 13px;
  line-height: 1.8;
  margin: 0;
  color: #334155;
}
ul {
  padding-left: 16px;
  font-size: 12px;
  line-height: 1.8;
  overflow-wrap: anywhere;
}
</style>
