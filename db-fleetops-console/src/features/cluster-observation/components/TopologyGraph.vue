<script setup lang="ts">
import {
  computed,
  ref,
  useId,
  onMounted,
  onUpdated,
  onBeforeUnmount,
} from "vue";
import type { ComponentPublicInstance } from "vue";
import type { TopologyNode, TopologyEdge } from "../types";
import LoadColorSettings from "./LoadColorSettings.vue";
import { defaultLoadThresholds } from "../loadIntensity";
import NodeLoad from "./NodeLoad.vue";
import { selectShare, type NodeTelemetry } from "../nodeTelemetry";
const props = defineProps<{
  clusterId?: string;
  nodes: TopologyNode[];
  edges: TopologyEdge[];
  selectedId: string;
  telemetry?: Record<string, NodeTelemetry>;
}>();
const emit = defineEmits<{ select: [id: string] }>();
const marker = useId();
const thresholds = ref(defaultLoadThresholds());
const WIDTH = 920;
const CARD_WIDTH = 264;
const graph = ref<HTMLElement>();
const height = ref(300);
const bounds = ref<
  Record<string, { x: number; y: number; width: number; height: number }>
>({});
const elements = new Map<string, HTMLElement>();
let observer: ResizeObserver | undefined;

function measureNodes() {
  if (!graph.value) return;
  height.value = graph.value.offsetHeight;
  const next = Object.fromEntries(
    [...elements].map(([id, element]) => [
      id,
      {
        x: element.offsetLeft,
        y: element.offsetTop,
        width: element.offsetWidth,
        height: element.offsetHeight,
      },
    ]),
  );
  if (JSON.stringify(next) !== JSON.stringify(bounds.value))
    bounds.value = next;
}

function registerNode(
  id: string,
  element: Element | ComponentPublicInstance | null,
) {
  const previous = elements.get(id);
  if (previous === element) return;
  if (previous) observer?.unobserve(previous);
  if (element instanceof HTMLElement) {
    elements.set(id, element);
    observer?.observe(element);
  } else {
    elements.delete(id);
  }
}

onMounted(() => {
  observer = new ResizeObserver(measureNodes);
  if (graph.value) observer.observe(graph.value);
  elements.forEach((element) => observer?.observe(element));
  measureNodes();
});
onUpdated(measureNodes);
onBeforeUnmount(() => observer?.disconnect());

const positioned = computed(() => {
  let replica = 0;
  let row = 0;
  return props.nodes.map((node) => ({
    ...node,
    label: node.role === "Replica" ? `Replica ${++replica}` : node.role,
    row: node.id === "proxy" ? undefined : ++row,
  }));
});
const paths = computed(() =>
  props.edges.flatMap((edge) => {
    const from = bounds.value[edge.source];
    const to = bounds.value[edge.target];
    if (!from || !to) return [];
    if (edge.kind === "replication") {
      return [
        {
          ...edge,
          d: `M ${from.x + from.width} ${from.y + from.height / 2} C 850 ${from.y + from.height / 2},850 ${to.y + to.height / 2},${to.x + to.width + 5} ${to.y + to.height / 2}`,
        },
      ];
    }
    return [
      {
        ...edge,
        d: `M ${from.x + from.width} ${from.y + from.height / 2} C 370 ${from.y + from.height / 2},370 ${to.y + to.height / 2},${to.x - 5} ${to.y + to.height / 2}`,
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
      </div>
      <span class="live-label">현재 구성</span>
    </div>
    <LoadColorSettings
      v-if="clusterId"
      :cluster-id="clusterId"
      @change="thresholds = $event"
    />
    <div class="legend">
      <span>━━ 라우팅</span><span>┄┄ Replication</span
      ><span>흐린 선: 상태 확인 불가</span>
    </div>
    <div
      class="graph-scroll"
      tabindex="0"
      aria-label="노드 연결도, 가로로 스크롤할 수 있습니다"
    >
      <div ref="graph" class="graph" :style="{ width: `${WIDTH}px` }">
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
          :ref="(element) => registerNode(node.id, element)"
          type="button"
          :class="['node', node.tone, { selected: selectedId === node.id }]"
          :style="{
            gridColumn: node.id === 'proxy' ? 1 : 2,
            gridRow:
              node.id === 'proxy'
                ? `1 / span ${Math.max(1, nodes.filter((n) => n.id !== 'proxy').length)}`
                : node.row,
            width: `${CARD_WIDTH}px`,
          }"
          :aria-pressed="selectedId === node.id"
          @click="emit('select', node.id)"
        >
          <span class="node-role">{{ node.label }}</span>
          <span class="node-status"><span class="dot" />{{ node.status }}</span>
          <NodeLoad
            v-if="node.id !== 'proxy'"
            :metrics="telemetry?.[node.id]"
            :thresholds="thresholds"
            :share="
              selectShare(
                node.id,
                nodes.filter((n) => n.id !== 'proxy').map((n) => n.id),
                telemetry ?? {},
              )
            "
          />
          <span v-else class="proxy-routing">{{ node.routing }}</span>
        </button>
      </div>
    </div>
  </section>
</template>
<style scoped>
.topology {
  border: 1px solid #dedede;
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
  color: #666666;
  overflow-wrap: anywhere;
}
.live-label {
  align-self: start;
  padding: 5px 9px;
  border-radius: 5px;
  color: #404040;
  background: #f5f5f5;
  font-size: 12px;
  white-space: nowrap;
}
.legend {
  display: flex;
  flex-wrap: wrap;
  gap: 18px;
  padding: 0 24px 14px;
  font-size: 12px;
  color: #666666;
}
.graph-scroll {
  overflow: auto;
  background: #fafafa;
  border-block: 1px solid #e5e5e5;
}
.graph {
  position: relative;
  margin: auto;
  box-sizing: border-box;
  display: grid;
  grid-template-columns: 264px 264px;
  column-gap: 152px;
  row-gap: 32px;
  align-items: center;
  padding: 40px 34px 32px;
  min-height: 300px;
}
svg {
  width: 100%;
  height: 100%;
  position: absolute;
  inset: 0;
  pointer-events: none;
}
.edge {
  stroke: #555555;
  stroke-width: 2;
}
.replication {
  stroke: #555555;
  stroke-dasharray: 5 4;
}
.inactive {
  stroke: #aaaaaa;
  opacity: 0.6;
}
.edge-label {
  fill: #737373;
  font-size: 12px;
}
.node {
  position: relative;
  box-sizing: border-box;
  min-width: 0;
  display: grid;
  gap: 5px;
  text-align: left;
  padding: 12px 16px;
  background: white;
  border: 1px solid #d4d4d4;
  border-left: 4px solid #999999;
  border-radius: 8px;
  cursor: pointer;
  color: #333333;
}
.node:hover,
.node:focus-visible {
  outline: 2px solid #444444;
  outline-offset: 3px;
}
.node.selected {
  box-shadow: 0 0 0 2px #444444;
}
.node-role {
  font-weight: 700;
  font-size: 13px;
}
.proxy-routing {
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
  background: #999999;
}
.healthy {
  border-left-color: #555555;
}
.healthy .dot {
  background: #34805c;
}
.failed {
  border-left-color: #b84141;
}
.failed .dot {
  background: #b84141;
}
.warning {
  border-left-color: #777777;
}
.warning .dot {
  background: #777777;
}
.caption {
  padding: 14px 24px;
  line-height: 1.7;
}
</style>
