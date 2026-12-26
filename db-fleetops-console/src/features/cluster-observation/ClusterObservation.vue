<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { Cluster, Replica, HAStatus } from "../../api/clusterApi";
import type { TransitionTimeline } from "./types";
import {
  buildTopology,
  pathLabels,
  isObservationCurrent,
} from "./observationViewModel";
import ClusterSummary from "./components/ClusterSummary.vue";
import TopologyGraph from "./components/TopologyGraph.vue";
import NodeDetails from "./components/NodeDetails.vue";
import TransitionEvents from "./components/TransitionEvents.vue";
const props = defineProps<{
  cluster: Cluster;
  replicas: Replica[];
  ha: HAStatus | null;
  stale: boolean;
  receivedAt: number | null;
  elapsedMillis: number;
  selectedTransitionId: string;
  timeline: TransitionTimeline | null;
  timelineLoading: boolean;
  timelineError: string;
}>();
const emit = defineEmits<{ selectTransition: [id: string] }>();
const selectedNodeId = ref("");
const topology = computed(() =>
  buildTopology(
    props.cluster,
    props.replicas,
    props.ha,
    props.stale,
    props.elapsedMillis,
  ),
);
const selectedNode = computed(() =>
  topology.value.nodes.find((node) => node.id === selectedNodeId.value),
);
watch(
  () => props.cluster.clusterId,
  () => {
    selectedNodeId.value = props.cluster.primaryInstanceId;
  },
  { immediate: true },
);
</script>
<template>
  <div class="observation">
    <ClusterSummary
      :cluster="cluster"
      :ha="ha"
      :stale="stale"
      :received-at="receivedAt"
    />
    <div class="workspace">
      <TopologyGraph
        :host-id="cluster.hostId"
        :nodes="topology.nodes"
        :edges="topology.edges"
        :selected-id="selectedNodeId"
        @select="selectedNodeId = $event"
      /><NodeDetails
        :node="selectedNode"
        :connections="
          topology.edges.filter(
            (edge) =>
              edge.source === selectedNodeId || edge.target === selectedNodeId,
          )
        "
      />
    </div>
    <div class="paths" aria-label="헬스 체크">
      <div v-for="(label, key) in pathLabels" :key="key">
        <strong>{{ label }}</strong
        ><span>{{
          !stale &&
          ha?.paths[key]?.known &&
          isObservationCurrent(
            ha.sampledAt,
            ha.paths[key]?.validUntil,
            elapsedMillis,
          )
            ? `성공 ${ha.paths[key]!.successes}회 · 실패 ${ha.paths[key]!.failures}회`
            : "신선한 상태 확인 불가"
        }}</span>
      </div>
    </div>
    <TransitionEvents
      :available="ha !== null"
      :transitions="ha?.transitions ?? []"
      :selected-id="selectedTransitionId"
      :timeline="timeline"
      :loading="timelineLoading"
      :error="timelineError"
      @select="emit('selectTransition', $event)"
    />
  </div>
</template>
<style scoped>
.observation {
  display: grid;
  gap: 20px;
}
.workspace {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 300px;
  gap: 16px;
}
.paths {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}
.paths div {
  border-left: 3px solid #cbd5e1;
  padding: 4px 14px;
  display: grid;
  gap: 8px;
}
.paths strong {
  font-size: 13px;
  color: #334155;
}
.paths span {
  font-size: 12px;
  color: #64748b;
}
@media (max-width: 1250px) {
  .workspace {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 650px) {
  .paths {
    grid-template-columns: 1fr;
  }
}
</style>
