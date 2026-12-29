<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { Cluster, Replica, HAStatus } from "../../api/clusterApi";
import type { TransitionTimeline } from "./types";
import { buildTopology } from "./observationViewModel";
import { useNodeTelemetry } from "./nodeTelemetry";
import ClusterSummary from "./components/ClusterSummary.vue";
import TopologyGraph from "./components/TopologyGraph.vue";
import NodeDetails from "./components/NodeDetails.vue";
import ReplicationProgress from "./components/ReplicationProgress.vue";
const props = defineProps<{
  cluster: Cluster;
  replicas: Replica[];
  ha: HAStatus | null;
  stale: boolean;
  receivedAt: number | null;
  elapsedMillis: number;
  selectedTransitionId: string;
  timeline: TransitionTimeline | null;
}>();
const selectedNodeId = ref("");
const { nodes: telemetry, error: telemetryError } = useNodeTelemetry(
  computed(() => props.cluster.clusterId),
);
const topology = computed(() =>
  buildTopology(
    props.cluster,
    props.replicas,
    props.ha,
    props.stale,
    props.elapsedMillis,
  ),
);
const selectedReplica = computed(() =>
  props.replicas.find(
    (replica) =>
      replica.instanceId === selectedNodeId.value &&
      replica.instanceId !== props.cluster.primaryInstanceId,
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
        :cluster-id="cluster.clusterId"
        :nodes="topology.nodes"
        :edges="topology.edges"
        :selected-id="selectedNodeId"
        :telemetry="telemetry"
        @select="selectedNodeId = $event"
      /><NodeDetails
        :node="selectedNode"
        :metrics="telemetry[selectedNodeId]"
        :telemetry-error="telemetryError"
        :connections="
          topology.edges.filter(
            (edge) =>
              edge.source === selectedNodeId || edge.target === selectedNodeId,
          )
        "
      />
    </div>
    <ReplicationProgress
      v-if="selectedReplica"
      :replicas="[selectedReplica]"
      :primary-id="cluster.primaryInstanceId"
      :stale="stale"
      :elapsed-millis="elapsedMillis"
      :timeline="
        timeline?.transitionId === selectedTransitionId &&
        timeline.targetInstanceId === selectedReplica.instanceId
          ? timeline
          : null
      "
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
@media (max-width: 1250px) {
  .workspace {
    grid-template-columns: 1fr;
  }
}
</style>
