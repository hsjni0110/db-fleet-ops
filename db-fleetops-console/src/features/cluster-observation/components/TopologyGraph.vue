<script setup lang="ts">
import { computed, useId } from "vue";
import type { TopologyNode, TopologyEdge } from "../types";
const props = defineProps<{
  nodes: TopologyNode[];
  edges: TopologyEdge[];
  selectedId: string;
  hostId: string;
}>();
const emit = defineEmits<{ select: [id: string] }>();
const marker = useId();
const WIDTH = 920;
const ROW_HEIGHT = 116;
const CARD_WIDTH = 264;
const height = computed(() =>
  Math.max(300, (props.nodes.length - 1) * ROW_HEIGHT + 50),
);
const positioned = computed(() =>
  props.nodes.map((node, index) => ({
    ...node,
    x: index === 0 ? 34 : 450,
    y: index === 0 ? height.value / 2 - 45 : 26 + (index - 1) * ROW_HEIGHT,
  })),
);
const paths = computed(() =>
  props.edges.flatMap((edge) => {
    const from = positioned.value.find((node) => node.id === edge.source);
    const to = positioned.value.find((node) => node.id === edge.target);
    if (!from || !to) return [];
    if (edge.kind === "replication") {
      return [
        {
          ...edge,
          d: `M ${from.x + CARD_WIDTH} ${from.y + 48} C 850 ${from.y + 48},850 ${to.y + 48},${to.x + CARD_WIDTH + 5} ${to.y + 48}`,
        },
      ];
    }
    return [
      {
        ...edge,
        d: `M ${from.x + CARD_WIDTH} ${from.y + 48} C 370 ${from.y + 48},370 ${to.y + 48},${to.x - 5} ${to.y + 48}`,
      },
    ];
  }),
);
</script>
<template>
  <section class="topology" aria-labelledby="topology-heading">
    <div class="topology-title">
      <div>
        <h2 id="topology-heading">토폴로지</h2>
        <p>동일 Docker 호스트 · {{ hostId }}</p>
      </div>
      <span class="live-label">현재 구성</span>
    </div>
    <div class="legend">
      <span>━━ 라우팅</span><span>┄┄ Replication</span
      ><span>흐린 선: 상태 확인 불가</span>
    </div>
    <div
      class="graph-scroll"
      tabindex="0"
      aria-label="노드 연결도, 가로로 스크롤할 수 있습니다"
    >
      <div
        class="graph"
        :style="{ width: `${WIDTH}px`, height: `${height}px` }"
      >
        <svg :viewBox="`0 0 ${WIDTH} ${height}`" aria-hidden="true">
          <defs>
            <marker
              :id="marker"
              viewBox="0 0 10 10"
              refX="9"
              refY="5"
              markerWidth="6"
              markerHeight="6"
              orient="auto-start-reverse"
            >
              <path d="M 0 0 L 10 5 L 0 10 z" fill="context-stroke" />
            </marker>
          </defs>
          <path
            v-for="edge in paths"
            :key="edge.id"
            :d="edge.d"
            fill="none"
            :class="['edge', edge.kind, { inactive: !edge.active }]"
            :marker-end="`url(#${marker})`"
          >
            <title>{{ edge.label }}</title>
          </path>
          <text x="305" y="22" class="edge-label">쓰기 / 읽기</text>
          <text x="790" y="22" class="edge-label">복제</text>
        </svg>
        <button
          v-for="node in positioned"
          :key="node.id"
          type="button"
          :class="['node', node.tone, { selected: selectedId === node.id }]"
          :style="{
            left: `${node.x}px`,
            top: `${node.y}px`,
            width: `${CARD_WIDTH}px`,
          }"
          :aria-pressed="selectedId === node.id"
          @click="emit('select', node.id)"
        >
          <span class="node-role">{{ node.role }}</span
          ><span class="node-id" :title="node.id">{{
            node.id === "proxy" ? "서비스 엔드포인트" : node.id
          }}</span>
          <span class="node-status"><span class="dot" />{{ node.status }}</span>
        </button>
      </div>
    </div>
    <p class="caption">
      단일 Docker 호스트 구성 · 호스트 장애에 대한 HA 미지원
    </p>
  </section>
</template>
<style scoped>
.topology {
  border: 1px solid #d9e1ea;
  border-radius: 12px;
  background: #fff;
  overflow: hidden;
}
.topology-title {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  padding: 20px 24px 12px;
}
h2 {
  font-size: 18px;
  margin: 0 0 6px;
}
p {
  margin: 0;
  font-size: 13px;
  color: #526174;
  overflow-wrap: anywhere;
}
.live-label {
  align-self: start;
  padding: 5px 9px;
  border-radius: 5px;
  color: #214b8d;
  background: #edf4ff;
  font-size: 12px;
  white-space: nowrap;
}
.legend {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  padding: 0 24px 14px;
  font-size: 12px;
  color: #526174;
}
.graph-scroll {
  overflow: auto;
  background: #f7f9fc;
  border-block: 1px solid #e4eaf1;
}
.graph {
  position: relative;
  margin: auto;
}
svg {
  width: 100%;
  height: 100%;
  position: absolute;
}
.edge {
  stroke: #3971ad;
  stroke-width: 2;
}
.replication {
  stroke: #6f57a5;
  stroke-dasharray: 5 4;
}
.inactive {
  stroke: #aab4c1;
  opacity: 0.6;
}
.edge-label {
  fill: #64748b;
  font-size: 12px;
}
.node {
  position: absolute;
  display: grid;
  gap: 5px;
  text-align: left;
  padding: 12px 16px;
  background: white;
  border: 1px solid #cbd5e1;
  border-left: 4px solid #8795a6;
  border-radius: 8px;
  cursor: pointer;
  color: #253348;
}
.node:hover,
.node:focus-visible {
  outline: 2px solid #3b73bc;
  outline-offset: 3px;
}
.node.selected {
  box-shadow: 0 0 0 2px #2b64ad;
}
.node-role {
  font-weight: 700;
  font-size: 13px;
}
.node-id {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: monospace;
  font-size: 12px;
}
.node-status {
  display: flex;
  align-items: center;
  gap: 7px;
  font-size: 12px;
}
.dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #8795a6;
}
.healthy {
  border-left-color: #24805d;
}
.healthy .dot {
  background: #24805d;
}
.failed {
  border-left-color: #b84141;
}
.failed .dot {
  background: #b84141;
}
.warning {
  border-left-color: #a96b12;
}
.warning .dot {
  background: #a96b12;
}
.caption {
  padding: 14px 24px;
  line-height: 1.7;
}
</style>
