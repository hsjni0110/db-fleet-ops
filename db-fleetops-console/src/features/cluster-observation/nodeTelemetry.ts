import { computed, onMounted, onUnmounted, ref, watch, type Ref } from "vue";
import { http, getApiErrorMessage } from "../../api/http";
import { isObservationCurrent } from "./observationViewModel";

/** 속도는 연속 관측의 차이이며 null은 미수집이다. CPU 100%는 코어 하나의 사용량이다. */
export interface NodeTelemetry {
  instanceId: string;
  observedAt: string;
  validUntil: string;
  cpuPercent: number | null;
  memoryBytes: number | null;
  memoryLimitBytes: number | null;
  diskReadBytesPerSecond: number | null;
  diskWriteBytesPerSecond: number | null;
  selectPerSecond: number | null;
  connections: number | null;
  error: string;
}
export interface TelemetryView {
  sampledAt: string;
  nodes: NodeTelemetry[];
}

/** HA 조회 실패 여부와 독립적으로 부하를 갱신하며 이전 클러스터의 응답을 폐기한다. */
export function useNodeTelemetry(clusterId: Ref<string>) {
  const view = ref<TelemetryView | null>(null);
  const error = ref("");
  const elapsed = ref(Infinity);
  let controller: AbortController | undefined;
  let startedAt = 0;
  let disposed = false;
  let inFlight = false;
  async function refresh() {
    if (disposed || inFlight || !clusterId.value) return;
    const id = clusterId.value;
    const request = new AbortController();
    controller = request;
    inFlight = true;
    const started = performance.now();
    try {
      const response = await http.get<TelemetryView>(
        `/api/clusters/${encodeURIComponent(id)}/telemetry`,
        { signal: request.signal },
      );
      if (disposed || request.signal.aborted || clusterId.value !== id) return;
      view.value = response.data;
      startedAt = started;
      elapsed.value = performance.now() - started;
      error.value = "";
    } catch (cause) {
      if (!disposed && !request.signal.aborted && clusterId.value === id) {
        view.value = null;
        error.value = getApiErrorMessage(cause);
      }
    } finally {
      if (controller === request) inFlight = false;
    }
  }
  let polling: ReturnType<typeof setInterval>;
  let clock: ReturnType<typeof setInterval>;
  watch(clusterId, () => {
    controller?.abort();
    inFlight = false;
    view.value = null;
    error.value = "";
    void refresh();
  });
  onMounted(() => {
    void refresh();
    polling = setInterval(() => void refresh(), 5000);
    clock = setInterval(() => {
      elapsed.value = performance.now() - startedAt;
    }, 1000);
  });
  onUnmounted(() => {
    disposed = true;
    controller?.abort();
    clearInterval(polling);
    clearInterval(clock);
  });
  const nodes = computed(() =>
    Object.fromEntries(
      (view.value?.nodes ?? [])
        .filter((node) =>
          isObservationCurrent(
            view.value?.sampledAt,
            node.validUntil,
            elapsed.value,
          ),
        )
        .map((node) => [node.instanceId, node]),
    ),
  );
  return { nodes, error };
}

export function metricNumber(value: number | null | undefined, digits = 1) {
  return value == null || !Number.isFinite(value) || value < 0
    ? "—"
    : value.toLocaleString("ko-KR", { maximumFractionDigits: digits });
}
export function metricBytes(value: number | null | undefined) {
  if (value == null || !Number.isFinite(value) || value < 0) return "—";
  const units = ["B", "KiB", "MiB", "GiB"];
  let index = 0;
  while (value >= 1024 && index < units.length - 1) {
    value /= 1024;
    index++;
  }
  return `${metricNumber(value)} ${units[index]}`;
}
/** 모든 표시 노드가 관측된 경우에만 SELECT 처리 비율을 계산한다. */
export function selectShare(
  id: string,
  ids: string[],
  metrics: Record<string, NodeTelemetry>,
): number | null {
  if (
    !ids.includes(id) ||
    ids.some((key) => metrics[key]?.selectPerSecond == null)
  )
    return null;
  const total = ids.reduce(
    (sum, key) => sum + metrics[key]!.selectPerSecond!,
    0,
  );
  return total > 0 ? (metrics[id]!.selectPerSecond! / total) * 100 : null;
}
