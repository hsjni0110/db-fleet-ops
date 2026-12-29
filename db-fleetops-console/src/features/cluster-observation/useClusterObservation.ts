import { computed, onMounted, onUnmounted, ref, type Ref } from "vue";
import {
  getHAStatus,
  getReadScaling,
  listClusters,
  listReplicas,
} from "../../api/clusterApi";
import type {
  Cluster,
  Replica,
  HAStatus,
  ReadScaling,
} from "../../api/clusterApi";
import { http, getApiErrorMessage } from "../../api/http";
import { isObservationCurrent } from "./observationViewModel";
import { latestRequest } from "./latestRequest";
import type { TransitionTimeline } from "./types";

const POLL_MILLIS = 5000;

/** 한 화면의 관측을 갱신하며 취소·역순 응답·전환 도중 다른 버전의 응답 혼합을 차단합니다. */
export function useClusterObservation(
  selectedId: Ref<string>,
  databaseId: () => number | undefined,
) {
  const clusters = ref<Cluster[]>([]);
  const replicas = ref<Replica[]>([]);
  const ha = ref<HAStatus | null>(null);
  const scaling = ref<ReadScaling | null>(null);
  const error = ref("");
  const loading = ref(false);
  const receivedAt = ref<number | null>(null);
  const now = ref(Date.now());
  const monotonicNow = ref(performance.now());
  const requestStartedAt = ref<number | null>(null);
  const elapsedMillis = computed(() =>
    requestStartedAt.value === null
      ? Infinity
      : Math.max(0, monotonicNow.value - requestStartedAt.value),
  );
  const selectedTransitionId = ref("");
  const followLatestTransition = ref(true);
  const timeline = ref<TransitionTimeline | null>(null);
  const timelineError = ref("");
  const timelineLoading = ref(false);
  const snapshotRequest = latestRequest();
  const timelineRequest = latestRequest();
  let disposed = false;
  let pollTimer: ReturnType<typeof setInterval>;
  let clockTimer: ReturnType<typeof setInterval>;
  const cluster = computed(() =>
    clusters.value.find((item) => item.clusterId === selectedId.value),
  );
  const stale = computed(
    () =>
      !receivedAt.value ||
      !!error.value ||
      elapsedMillis.value >= POLL_MILLIS ||
      Object.values(ha.value?.paths ?? {}).some(
        (path) =>
          path.known &&
          !isObservationCurrent(
            ha.value?.sampledAt,
            path.validUntil,
            elapsedMillis.value,
          ),
      ),
  );

  async function refreshTimeline() {
    const clusterId = selectedId.value;
    const transitionId = selectedTransitionId.value;
    if (!clusterId || !transitionId || disposed) return;
    timelineLoading.value = true;
    await timelineRequest.run(
      async (signal) =>
        (
          await http.get<TransitionTimeline>(
            `/api/clusters/${encodeURIComponent(clusterId)}/transitions/${encodeURIComponent(transitionId)}/timeline`,
            { signal },
          )
        ).data,
      (result) => {
        if (result.transitionId !== transitionId) {
          timeline.value = null;
          timelineError.value = "다른 전환 응답을 받아 표시를 중단했습니다.";
        } else {
          timeline.value = result;
          timelineError.value = "";
        }
        timelineLoading.value = false;
      },
      (failure) => {
        timeline.value = null;
        timelineError.value = getApiErrorMessage(failure);
        timelineLoading.value = false;
      },
    );
  }

  function selectTransition(id: string) {
    followLatestTransition.value = id === ha.value?.transitions[0]?.id;
    timelineRequest.cancel();
    selectedTransitionId.value = id;
    timeline.value = null;
    timelineError.value = "";
    timelineLoading.value = false;
    void refreshTimeline();
  }

  function clearSelection() {
    snapshotRequest.cancel();
    timelineRequest.cancel();
    replicas.value = [];
    ha.value = null;
    scaling.value = null;
    receivedAt.value = null;
    selectedTransitionId.value = "";
    followLatestTransition.value = true;
    timeline.value = null;
    timelineError.value = "";
    timelineLoading.value = false;
  }

  async function refresh() {
    if (disposed) return;
    loading.value = true;
    const startedAt = performance.now();
    await snapshotRequest.run(
      async (signal) => {
        const rows = await listClusters(signal);
        const id =
          selectedId.value ||
          rows.find((item) => item.primaryDatabaseId === databaseId())
            ?.clusterId ||
          rows[0]?.clusterId ||
          "";
        const current = rows.find((item) => item.clusterId === id);
        if (!current)
          return {
            rows,
            id: "",
            replicas: [] as Replica[],
            ha: null,
            scaling: null,
          };
        const [replicaRows, status, scale] = await Promise.all([
          listReplicas(id, signal),
          getHAStatus(id, signal),
          getReadScaling(id, signal),
        ]);
        const latest = (await listClusters(signal)).find(
          (item) => item.clusterId === id,
        );
        if (
          !latest ||
          latest.topologyVersion !== current.topologyVersion ||
          latest.primaryInstanceId !== current.primaryInstanceId ||
          status.clusterId !== id ||
          status.topologyVersion !== current.topologyVersion ||
          status.primaryInstanceId !== current.primaryInstanceId
        ) {
          throw new Error(
            "토폴로지가 변경됐거나 관측 API 버전이 다릅니다. 다음 조회에서 다시 확인합니다.",
          );
        }
        return { rows, id, replicas: replicaRows, ha: status, scaling: scale };
      },
      (result) => {
        clusters.value = result.rows;
        selectedId.value = result.id;
        replicas.value = result.replicas;
        ha.value = result.ha;
        scaling.value = result.scaling;
        requestStartedAt.value = startedAt;
        monotonicNow.value = performance.now();
        receivedAt.value = Date.now();
        now.value = Date.now();
        error.value = "";
        loading.value = false;
        if (
          followLatestTransition.value ||
          !result.ha?.transitions.some(
            (run) => run.id === selectedTransitionId.value,
          )
        ) {
          const latestId = result.ha?.transitions[0]?.id ?? "";
          if (latestId !== selectedTransitionId.value)
            selectTransition(latestId);
        }
      },
      (failure) => {
        ha.value = null;
        scaling.value = null;
        error.value = getApiErrorMessage(failure);
        loading.value = false;
      },
    );
  }

  onMounted(() => {
    void refresh();
    pollTimer = setInterval(() => {
      if (!loading.value) void refresh();
      if (!timelineLoading.value) void refreshTimeline();
    }, POLL_MILLIS);
    clockTimer = setInterval(() => {
      now.value = Date.now();
      monotonicNow.value = performance.now();
    }, 250);
  });
  onUnmounted(() => {
    disposed = true;
    clearInterval(pollTimer);
    clearInterval(clockTimer);
    snapshotRequest.cancel();
    timelineRequest.cancel();
  });
  return {
    clusters,
    replicas,
    ha,
    scaling,
    cluster,
    error,
    loading,
    receivedAt,
    now,
    stale,
    elapsedMillis,
    refresh,
    clearSelection,
    selectedTransitionId,
    timeline,
    timelineError,
    timelineLoading,
    selectTransition,
  };
}
