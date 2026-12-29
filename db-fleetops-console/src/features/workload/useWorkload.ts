import { computed, onBeforeUnmount, reactive, ref, watch } from "vue";
import {
  listClusters,
  listReplicas,
  type Replica,
  type Cluster,
} from "../../api/clusterApi";
import { getApiErrorMessage, getProblemDetail } from "../../api/http";
import { workloadApi } from "./api";
import {
  activeRuntime,
  canStart,
  createRequestGuard,
  defaultOptions,
  initialRules,
  needsPoll,
  parseTuples,
  selectableDatabases,
} from "./workloadForm";
import type { Rule, Schema, Spec, Workload } from "./types";

/** 선택 대상과 입력 버전에 연결된 조회·미리보기 및 실행 이력을 관리합니다. */
export function useWorkload(
  api = workloadApi,
  replicaLoader = listReplicas,
  clusterLoader = listClusters,
) {
  const operation = ref<"INSERT" | "SELECT">("INSERT");
  const query = ref("");
  const inspecting = ref(false);
  const autoInspect = ref(false);
  let inspectTimer: ReturnType<typeof setTimeout> | undefined;
  const target = ref<"WRITE_ENDPOINT" | "READ_ENDPOINT" | "REPLICA">(
    "WRITE_ENDPOINT",
  );
  const replicaInstanceId = ref("");
  const replicas = ref<Replica[]>([]);
  const queryTimeoutSeconds = ref(30);
  const selectedReplica = computed(() =>
    replicas.value.find((r) => r.instanceId === replicaInstanceId.value),
  );
  const targetSpec = () =>
    operation.value === "SELECT"
      ? {
          operation: "SELECT" as const,
          target: target.value,
          ...(target.value === "REPLICA"
            ? {
                replicaInstanceId: replicaInstanceId.value,
                replicaServerUuid: selectedReplica.value?.serverUuid,
              }
            : {}),
        }
      : {};
  let replicaRequest = 0;
  async function refreshReplicas() {
    const ticket = ++replicaRequest;
    const id = clusterId.value;
    replicas.value = [];
    if (!id) return;
    try {
      const result = await replicaLoader(id);
      if (ticket === replicaRequest && !disposed)
        replicas.value = result.filter((r) =>
          ["READY", "CATCHING_UP"].includes(r.state),
        );
    } catch (e) {
      if (ticket === replicaRequest && !disposed)
        error.value = getApiErrorMessage(e);
    }
  }
  const clusters = ref<Cluster[]>([]),
    clusterId = ref(""),
    databaseName = ref(""),
    tableName = ref("");
  const databases = ref<string[]>([]),
    tables = ref<{ name: string; engine: string }[]>([]),
    schema = ref<Schema | null>(null);
  const rules = ref<Rule[]>([]),
    fkInputs = ref<Record<string, string>>({}),
    options = reactive(defaultOptions());
  const preview = ref<Workload | null>(null),
    inspection = ref<Workload | null>(null),
    history = ref<Workload[]>([]);
  const error = ref(""),
    historyError = ref(""),
    busy = ref(false),
    starting = ref(false),
    confirmed = ref(false),
    loaded = ref(false);
  const guard = createRequestGuard();
  let disposed = false,
    timer: ReturnType<typeof setTimeout> | undefined;
  let startRequest: { previewId: string; requestId: string } | null = null;
  const unresolvedStart = ref(false);
  function invalidate() {
    guard.invalidate();
    preview.value = null;
    confirmed.value = false;
    busy.value = false;
    inspecting.value = false;
    error.value = "";
  }
  watch(
    clusterId,
    () => {
      invalidate();
      databaseName.value = "";
      tableName.value = "";
      databases.value = [];
      tables.value = [];
      schema.value = null;
      inspection.value = null;
      replicaInstanceId.value = "";
      if (operation.value === "SELECT") void refreshReplicas();
    },
    { flush: "sync" },
  );
  watch(
    databaseName,
    () => {
      invalidate();
      tableName.value = "";
      tables.value = [];
      schema.value = null;
      inspection.value = null;
    },
    { flush: "sync" },
  );
  watch(
    tableName,
    () => {
      invalidate();
      schema.value = null;
      inspection.value = null;
    },
    { flush: "sync" },
  );
  watch(
    operation,
    () => {
      invalidate();
      schema.value = null;
      inspection.value = null;
      tables.value = [];
      databases.value = [];
      databaseName.value = "";
      tableName.value = "";
      if (operation.value === "SELECT") void refreshReplicas();
    },
    { flush: "sync" },
  );
  watch(
    [target, replicaInstanceId],
    () => {
      invalidate();
      schema.value = null;
      inspection.value = null;
      databases.value = [];
      tables.value = [];
      databaseName.value = "";
      tableName.value = "";
    },
    { flush: "sync" },
  );
  watch([query, queryTimeoutSeconds], invalidate, { flush: "sync" });
  watch([rules, fkInputs, options], invalidate, { deep: true, flush: "sync" });
  const reserved = computed(() =>
    history.value.some(
      (w) => w.clusterId === clusterId.value && activeRuntime(w),
    ),
  );
  const locked = computed(
    () => starting.value || unresolvedStart.value || reserved.value,
  );
  const ready = computed(
    () =>
      loaded.value &&
      !historyError.value &&
      !locked.value &&
      !busy.value &&
      confirmed.value &&
      canStart(
        preview.value,
        clusterId.value,
        databaseName.value,
        tableName.value,
      ),
  );
  // 선택 변경을 한 번으로 묶고 실행 중인 대상에는 자동 조회를 보내지 않는다.
  watch(
    [
      clusterId,
      operation,
      target,
      replicaInstanceId,
      () =>
        operation.value === "SELECT" && target.value === "REPLICA"
          ? selectedReplica.value?.serverUuid
          : null,
      databaseName,
      tableName,
      autoInspect,
    ],
    () => {
      clearTimeout(inspectTimer);
      if (
        !autoInspect.value ||
        locked.value ||
        !clusterId.value ||
        (operation.value === "SELECT" &&
          target.value === "REPLICA" &&
          !selectedReplica.value)
      )
        return;
      inspectTimer = setTimeout(() => {
        if (!disposed && !locked.value) void inspect();
      }, 250);
    },
  );
  watch(locked, (value, previous) => {
    if (
      previous &&
      !value &&
      autoInspect.value &&
      !inspection.value &&
      clusterId.value
    )
      void inspect();
  });
  async function settle(
    w: Workload,
    ticket: number,
    receive: (w: Workload) => void,
  ) {
    while (!disposed && guard.current(ticket)) {
      receive(w);
      if (!needsPoll(w)) return w;
      await new Promise((resolve) => setTimeout(resolve, 1000));
      if (disposed || !guard.current(ticket)) return null;
      w = await api.get(w.id);
    }
    return null;
  }
  async function inspect() {
    clearTimeout(inspectTimer);
    invalidate();
    inspecting.value = true;
    const ticket = guard.capture();
    busy.value = true;
    const inspectionTarget = {
      ...targetSpec(),
      databaseName: databaseName.value,
      tableName: tableName.value,
    };
    try {
      const w = await settle(
        await api.inspect(clusterId.value, inspectionTarget),
        ticket,
        (value) => {
          inspection.value = value;
        },
      );
      if (!w || !guard.current(ticket)) return;
      if (w.state !== "SUCCEEDED") {
        error.value = w.reason || "스키마 조회를 완료하지 못했습니다.";
        return;
      }
      if (!inspectionTarget.databaseName)
        databases.value = selectableDatabases(w.result?.databases ?? []);
      else if (!inspectionTarget.tableName)
        tables.value = w.result?.tables ?? [];
      else if (w.result?.schema) {
        schema.value = w.result.schema;
        rules.value = initialRules(w.result.schema);
        fkInputs.value = Object.fromEntries(
          (w.result.schema.foreignKeys ?? []).map((f) => [f.name, "[]"]),
        );
      }
    } catch (e) {
      if (guard.current(ticket)) error.value = getApiErrorMessage(e);
    } finally {
      if (guard.current(ticket)) {
        busy.value = false;
        inspecting.value = false;
      }
    }
  }
  async function makePreview() {
    invalidate();
    const ticket = guard.capture();
    busy.value = true;
    try {
      const s = schema.value;
      if (!s && operation.value !== "SELECT")
        throw new Error("스키마를 먼저 조회하세요.");
      const spec: Spec =
        operation.value === "SELECT"
          ? {
              ...targetSpec(),
              databaseName: databaseName.value,
              tableName: tableName.value,
              query: query.value,
              queryTimeoutSeconds: queryTimeoutSeconds.value,
              options: { ...options, rowsPerTransaction: 1 },
            }
          : {
              databaseName: databaseName.value,
              tableName: tableName.value,
              fingerprint: s!.fingerprint,
              rules: rules.value,
              foreignKeyRules: (s!.foreignKeys ?? []).map((f) => ({
                constraint: f.name,
                tuples: parseTuples(
                  fkInputs.value[f.name] ?? "",
                  f.columns.length,
                ),
              })),
              options: { ...options },
            };
      const w = await settle(
        await api.preview(clusterId.value, JSON.parse(JSON.stringify(spec))),
        ticket,
        (value) => {
          preview.value = value;
        },
      );
      if (w && guard.current(ticket) && w.state !== "SUCCEEDED")
        error.value = w.reason || "미리보기를 완료하지 못했습니다.";
    } catch (e) {
      if (guard.current(ticket)) error.value = getApiErrorMessage(e);
    } finally {
      if (guard.current(ticket)) busy.value = false;
    }
  }
  function remember(w: Workload) {
    history.value = [w, ...history.value.filter((x) => x.id !== w.id)];
  }
  async function start() {
    if (!ready.value && !unresolvedStart.value) return;
    if (starting.value) return;
    if (!startRequest || !unresolvedStart.value)
      startRequest = {
        previewId: preview.value!.id,
        requestId: crypto.randomUUID(),
      };
    starting.value = true;
    error.value = "";
    try {
      remember(await api.start(startRequest.previewId, startRequest.requestId));
      unresolvedStart.value = false;
      startRequest = null;
      invalidate();
    } catch (e) {
      const status = getProblemDetail(e)?.status;
      unresolvedStart.value = !(
        status &&
        status >= 400 &&
        status < 500 &&
        status !== 408
      );
      if (!unresolvedStart.value) startRequest = null;
      error.value =
        getApiErrorMessage(e) +
        (unresolvedStart.value
          ? " · 실행 접수 여부를 확인하지 못했습니다. 같은 요청으로 다시 확인하세요."
          : "");
    } finally {
      starting.value = false;
    }
  }
  async function stop(w: Workload) {
    try {
      remember(await api.stop(w.id));
    } catch (e) {
      error.value = getApiErrorMessage(e);
    }
  }
  async function refresh() {
    const before = new Map(history.value.map((w) => [w.id, w]));
    try {
      const rows = await api.list();
      if (disposed) return;
      // 최근 목록에서 밀려난 활성 실행도 종료될 때까지 추적합니다.
      const missing = history.value.filter(
        (w) => activeRuntime(w) && !rows.some((x) => x.id === w.id),
      );
      const tracked = await Promise.all(missing.map((w) => api.get(w.id)));
      if (disposed) return;
      const changed = history.value.filter((w) => before.get(w.id) !== w);
      history.value = [...changed, ...tracked, ...rows].filter(
        (w, index, all) =>
          w.kind === "RUN" && all.findIndex((x) => x.id === w.id) === index,
      );
      loaded.value = true;
      historyError.value = "";
    } catch (e) {
      if (!disposed) historyError.value = getApiErrorMessage(e);
    }
  }
  async function initialize() {
    try {
      clusters.value = await clusterLoader();
    } catch (e) {
      error.value = getApiErrorMessage(e);
    }
    await refresh();
    if (!disposed) {
      autoInspect.value = true;
      if (clusters.value.length === 1 && !clusterId.value)
        clusterId.value = clusters.value[0]!.clusterId;
    }
    const poll = async () => {
      await refresh();
      if (!disposed) timer = setTimeout(poll, 2000);
    };
    if (!disposed) timer = setTimeout(poll, 2000);
  }
  onBeforeUnmount(() => {
    disposed = true;
    guard.invalidate();
    clearTimeout(timer);
    clearTimeout(inspectTimer);
  });
  return {
    operation,
    query,
    target,
    replicaInstanceId,
    replicas,
    queryTimeoutSeconds,
    clusters,
    clusterId,
    databaseName,
    tableName,
    databases,
    tables,
    schema,
    rules,
    fkInputs,
    options,
    preview,
    inspection,
    inspecting,
    history,
    error,
    historyError,
    busy,
    starting,
    confirmed,
    ready,
    locked,
    unresolvedStart,
    inspect,
    makePreview,
    start,
    stop,
    refresh,
    initialize,
  };
}
