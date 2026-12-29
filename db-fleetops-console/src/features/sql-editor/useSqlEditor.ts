import { computed, ref, onUnmounted, onMounted } from "vue";
import { getApiErrorMessage } from "../../api/http";
import { sqlEditorApi, setEditorAccessKey, hasEditorAccessKey } from "./api";
import type { SqlExecution, SqlTarget } from "./types";
import { tablesSql, columnsSql } from "./sqlText";

/** 실행 요청은 한 번만 보내고 응답 유실 시 같은 ID의 결과만 조회합니다. */
export function useSqlEditor(initialDatabaseId?: number, api = sqlEditorApi) {
  const targets = ref<SqlTarget[]>([]);
  const databaseId = ref<number | undefined>(initialDatabaseId);
  const authenticated = ref(false);
  const busy = ref(false);
  const refreshing = ref(false);
  const error = ref("");
  const execution = ref<SqlExecution | null>(null);
  const executionSql = ref("");
  const executionTarget = ref<SqlTarget | null>(null);
  const tables = ref<string[]>([]);
  const columns = ref<(string | null)[][]>([]);
  const history = ref<
    { sql: string; target: string; state: string; at: string }[]
  >([]);
  const target = computed(() =>
    targets.value.find((t) => t.databaseId === databaseId.value),
  );
  let disposed = false;
  onUnmounted(() => {
    disposed = true;
  });
  onMounted(() => {
    if (hasEditorAccessKey()) void unlock();
  });
  async function unlock(key?: string) {
    error.value = "";
    if (key !== undefined) setEditorAccessKey(key);
    try {
      targets.value = await api.targets();
      authenticated.value = true;
      if (databaseId.value === undefined)
        databaseId.value = targets.value[0]?.databaseId;
      else if (!targets.value.some((t) => t.databaseId === databaseId.value)) {
        databaseId.value = undefined;
        error.value =
          "요청한 DB는 현재 SQL Editor에서 사용할 수 없습니다. 실행할 DB를 직접 선택하세요.";
      }
    } catch (cause) {
      setEditorAccessKey("");
      error.value = getApiErrorMessage(cause);
    }
  }
  async function refreshTargets() {
    if (busy.value || refreshing.value) return;
    refreshing.value = true;
    error.value = "";
    try {
      const refreshed = await api.targets();
      targets.value = refreshed;
      execution.value = null;
      executionTarget.value = null;
      databaseId.value = undefined;
      tables.value = [];
      columns.value = [];
      error.value = "대상이 갱신되었습니다. 실행할 DB를 다시 선택하세요.";
    } catch (cause) {
      error.value = getApiErrorMessage(cause);
    } finally {
      refreshing.value = false;
    }
  }
  function selectTarget(id: number) {
    if (busy.value || refreshing.value) return;
    databaseId.value = id;
    tables.value = [];
    columns.value = [];
    execution.value = null;
    executionTarget.value = null;
    error.value = "";
  }
  async function poll(id: string): Promise<SqlExecution> {
    const until = Date.now() + 65000;
    let latest: SqlExecution | null = null;
    while (!disposed && Date.now() < until) {
      try {
        latest = await api.get(id);
        if (pendingId === id) execution.value = latest;
        if (latest.runtimeStopped) return latest;
      } catch {
        /* 조회 실패는 SQL 재실행으로 복구하지 않습니다. */
      }
      await new Promise((resolve) => setTimeout(resolve, 800));
    }
    throw new Error(
      latest?.state === "REQUIRES_INSPECTION"
        ? "실행 결과 또는 종료를 확인하지 못했습니다. 같은 SQL을 다시 실행하지 말고 DB 상태를 확인하세요."
        : "결과 조회가 중단됐습니다. 결과 다시 확인으로 조회하세요. SQL은 재실행하지 않습니다.",
    );
  }
  let pendingId: string | null = null;
  let pendingKind: "sql" | "tables" | "columns" = "sql";
  let checking = false;
  function complete(result: SqlExecution, id: string) {
    if (pendingId !== id) return;
    if (pendingKind === "sql") {
      history.value.unshift({
        sql: executionSql.value,
        target: executionTarget.value?.name ?? "",
        state: result.state,
        at: result.createdAt,
      });
      history.value = history.value.slice(0, 20);
    } else if (result.state === "SUCCEEDED") {
      if (pendingKind === "tables")
        tables.value = (result.result.rows ?? []).map((row) => row[0] ?? "");
      else columns.value = result.result.rows ?? [];
    }
    pendingId = null;
    busy.value = false;
  }
  async function run(
    sql: string,
    kind: "sql" | "tables" | "columns" = "sql",
  ): Promise<SqlExecution | undefined> {
    if (busy.value || refreshing.value || !target.value || !sql.trim()) return;
    busy.value = true;
    error.value = "";
    execution.value = null;
    executionSql.value = sql;
    executionTarget.value = { ...target.value };
    const id = crypto.randomUUID();
    pendingId = id;
    pendingKind = kind;
    checking = true;
    try {
      try {
        const captured = executionTarget.value;
        execution.value = await api.execute(
          id,
          captured.databaseId,
          sql,
          captured.instanceId,
          captured.serverUuid,
        );
      } catch (cause) {
        const status = (cause as { response?: { status?: number } }).response
          ?.status;
        if (status && status >= 400 && status < 500) {
          pendingId = null;
          throw cause;
        }
      }
      const result = execution.value?.runtimeStopped
        ? execution.value
        : await poll(id);
      complete(result, id);
      return result;
    } catch (cause) {
      error.value = getApiErrorMessage(cause);
    } finally {
      checking = false;
      busy.value = pendingId !== null;
    }
  }
  async function recheck() {
    if (!pendingId || checking) return;
    const id = pendingId;
    checking = true;
    error.value = "";
    try {
      complete(await poll(id), id);
    } catch (cause) {
      error.value = getApiErrorMessage(cause);
    } finally {
      checking = false;
    }
  }
  async function inspectTables() {
    if (!target.value) return;
    await run(tablesSql(target.value.databaseName), "tables");
  }
  async function inspectColumns(table: string) {
    if (!target.value) return;
    await run(columnsSql(target.value.databaseName, table), "columns");
  }

  return {
    targets,
    databaseId,
    target,
    authenticated,
    busy,
    refreshing,
    error,
    execution,
    executionSql,
    executionTarget,
    tables,
    columns,
    history,
    unlock,
    selectTarget,
    refreshTargets,
    run,
    recheck,
    inspectTables,
    inspectColumns,
  };
}
