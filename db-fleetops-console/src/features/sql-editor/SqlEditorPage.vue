<script setup lang="ts">
import { computed, ref, watch, onMounted, onUnmounted } from "vue";
import { useRoute, onBeforeRouteLeave } from "vue-router";
import { useSqlEditor } from "./useSqlEditor";
import { executionText, quoteIdentifier } from "./sqlText";
import SqlResult from "./SqlResult.vue";
const route = useRoute();
const editor = useSqlEditor(Number(route.query.databaseId) || undefined);
const {
  targets,
  databaseId,
  target,
  authenticated,
  busy,
  refreshing,
  error,
  execution,
  executionTarget,
  executionSql,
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
} = editor;
onBeforeRouteLeave(() => {
  if (!busy.value) return true;
  error.value =
    "실행 결과를 확인하는 동안에는 이 화면을 유지하세요. 결과 다시 확인으로 기존 실행을 조회할 수 있습니다.";
  return false;
});
function beforeUnload(event: BeforeUnloadEvent) {
  if (busy.value) {
    event.preventDefault();
    event.returnValue = "";
  }
}
onMounted(() => window.addEventListener("beforeunload", beforeUnload));
onUnmounted(() => window.removeEventListener("beforeunload", beforeUnload));
const key = ref("");
const search = ref("");
const sql = ref("SELECT DATABASE(), CURRENT_USER();");
const expandedDatabase = ref<number>();
const expandedTable = ref("");
const gutter = ref<HTMLElement>();
const lineCount = computed(() => sql.value.split("\n").length);
watch(databaseId, () => {
  expandedDatabase.value = undefined;
  expandedTable.value = "";
});
async function openDatabase(id: number) {
  if (expandedDatabase.value === id) {
    expandedDatabase.value = undefined;
    return;
  }
  if (databaseId.value !== id) selectTarget(id);
  await Promise.resolve();
  expandedDatabase.value = id;
  expandedTable.value = "";
  await inspectTables();
}
async function openTable(table: string) {
  if (expandedTable.value === table) {
    expandedTable.value = "";
    return;
  }
  expandedTable.value = table;
  columns.value = [];
  await inspectColumns(table);
}
function syncScroll() {
  if (gutter.value && input.value)
    gutter.value.scrollTop = input.value.scrollTop;
}
const input = ref<HTMLTextAreaElement>();
const activeTab = ref("result");
const filtered = computed(() =>
  targets.value.filter((t) =>
    `${t.name} ${t.databaseName}`
      .toLowerCase()
      .includes(search.value.toLowerCase()),
  ),
);
async function authenticate() {
  await unlock(key.value);
  key.value = "";
}
function execute() {
  activeTab.value = "result";
  void run(
    executionText(
      sql.value,
      input.value?.selectionStart ?? 0,
      input.value?.selectionEnd ?? 0,
    ),
  );
}
function sample(table: string) {
  if (!target.value) return;
  sql.value = `SELECT * FROM ${quoteIdentifier(target.value.databaseName)}.${quoteIdentifier(table)} LIMIT 100;`;
}
</script>
<template>
  <main class="sql-editor">
    <header class="editor-title">
      <div>
        <h1>SQL Editor</h1>
      </div>
    </header>
    <form
      v-if="!authenticated"
      class="access-panel"
      @submit.prevent="authenticate"
    >
      <h2>운영자 인증</h2>
      <p>
        서버의 <code>SQL_EDITOR_ACCESS_TOKEN</code> 값을 입력하세요. DB
        비밀번호는 필요하지 않습니다.
      </p>
      <label
        >SQL Editor 접근키<input
          v-model="key"
          type="password"
          autocomplete="off"
          required
      /></label>
      <button class="primary" type="submit">연결</button>
    </form>
    <p v-if="error" class="error" role="alert">
      {{ error }} <button v-if="busy" @click="recheck">결과 다시 확인</button>
    </p>
    <div v-if="authenticated" class="editor-layout">
      <aside class="schema-pane">
        <div class="schema-heading">
          <h2>데이터베이스</h2>
          <button
            :disabled="busy || refreshing"
            @click="refreshTargets"
            aria-label="데이터베이스 새로고침"
            title="새로고침"
          >
            ↻
          </button>
        </div>
        <input v-model="search" placeholder="DB 검색" aria-label="DB 검색" />
        <ul class="database-tree">
          <li v-for="item in filtered" :key="item.databaseId">
            <button
              class="tree-row"
              :class="{ selected: databaseId === item.databaseId }"
              :disabled="busy || refreshing"
              :aria-expanded="expandedDatabase === item.databaseId"
              @click="openDatabase(item.databaseId)"
            >
              <span class="chevron">{{
                expandedDatabase === item.databaseId ? "▾" : "▸"
              }}</span>
              <svg viewBox="0 0 20 20" aria-hidden="true">
                <ellipse cx="10" cy="4" rx="7" ry="2.5" />
                <path d="M3 4v11c0 3.5 14 3.5 14 0V4M3 9c0 3.5 14 3.5 14 0" />
              </svg>
              <span class="tree-name" :title="item.databaseName">{{
                item.name
              }}</span
              ><small>{{ item.role }}</small>
            </button>
            <ul v-if="expandedDatabase === item.databaseId" class="table-tree">
              <li v-if="busy && !tables.length" class="tree-empty">조회 중…</li>
              <li v-else-if="!tables.length" class="tree-empty">테이블 없음</li>
              <li v-for="table in tables" :key="table">
                <div class="table-row">
                  <button
                    class="tree-row"
                    :disabled="busy || refreshing"
                    :aria-expanded="expandedTable === table"
                    @click="openTable(table)"
                  >
                    <span class="chevron">{{
                      expandedTable === table ? "▾" : "▸"
                    }}</span
                    ><span aria-hidden="true">▦</span
                    ><span class="tree-name" :title="table">{{ table }}</span>
                  </button>
                  <button
                    class="select-table"
                    :disabled="busy || refreshing"
                    @click="sample(table)"
                    :aria-label="`${table} SELECT 작성`"
                    title="SELECT 작성"
                  >
                    SQL
                  </button>
                </div>
                <ul v-if="expandedTable === table" class="column-list">
                  <li v-for="(column, i) in columns" :key="i">
                    <code>{{ column[0] }}</code
                    ><small>{{ column[1] }}</small>
                  </li>
                </ul>
              </li>
            </ul>
          </li>
        </ul>
        <p v-if="!targets.length" class="muted">데이터베이스 없음</p>
      </aside>
      <section class="query-pane">
        <div v-if="target" class="connection">
          <strong>{{ target.databaseName }}</strong
          ><span class="role-badge">{{ target.role }}</span>
          <code class="connection-account">root@localhost</code>
        </div>
        <div class="query-toolbar">
          <button
            class="primary"
            :disabled="busy || refreshing || !target || !sql.trim()"
            @click="execute"
          >
            {{ busy ? "실행 중…" : "실행" }}</button
          ><kbd>⌘ / Ctrl ↵</kbd>
        </div>
        <div class="code-editor">
          <div ref="gutter" class="line-numbers" aria-hidden="true">
            <span v-for="line in lineCount" :key="line">{{ line }}</span>
          </div>
          <textarea
            ref="input"
            v-model="sql"
            aria-label="SQL 입력"
            spellcheck="false"
            wrap="off"
            @scroll="syncScroll"
            :disabled="busy || refreshing"
            @keydown="
              ($event.metaKey || $event.ctrlKey) &&
              $event.key === 'Enter' &&
              ($event.preventDefault(), execute())
            "
          />
        </div>
        <nav class="result-tabs" aria-label="SQL 출력">
          <button
            :class="{ active: activeTab === 'result' }"
            @click="activeTab = 'result'"
          >
            결과</button
          ><button
            :class="{ active: activeTab === 'history' }"
            @click="activeTab = 'history'"
          >
            실행 기록
          </button>
        </nav>
        <section class="output">
          <template v-if="activeTab === 'result'">
            <p v-if="executionTarget" class="execution-context">
              {{ executionTarget.databaseName }} · {{ executionTarget.role }}
            </p>
            <SqlResult v-if="execution" :execution="execution" />
            <p v-else class="muted">SQL을 실행하면 결과가 표시됩니다.</p>
            <details v-if="execution">
              <summary>실행한 SQL</summary>
              <pre>{{ executionSql }}</pre>
            </details>
          </template>
          <template v-else
            ><p class="muted">
              이 화면에서 실행한 최근 20개 SQL입니다. 새로고침하면 지워집니다.
            </p>
            <div v-for="(entry, i) in history" :key="i" class="history-entry">
              <small
                >{{ entry.target }} · {{ entry.state }} ·
                {{ new Date(entry.at).toLocaleTimeString() }}</small
              >
              <pre>{{ entry.sql }}</pre>
              <button :disabled="busy || refreshing" @click="sql = entry.sql">
                편집기에 넣기
              </button>
            </div></template
          >
        </section>
      </section>
    </div>
  </main>
</template>
<style scoped>
.sql-editor {
  padding: 24px;
  max-width: 1800px;
  margin: auto;
  color: var(--text, #1e293b);
}
h1 {
  font-size: 24px;
  margin: 0 0 20px;
}
h2 {
  font-size: 13px;
  margin: 12px 0;
}
p {
  font-size: 13px;
  line-height: 1.6;
}
.editor-title p,
.muted {
  color: var(--text-muted, #64748b);
}
.editor-layout {
  display: grid;
  grid-template-columns: 280px minmax(0, 1fr);
  border: 1px solid var(--border, #e2e8f0);
  border-radius: 8px;
  overflow: hidden;
  background: var(--surface, #fff);
}
.schema-pane {
  padding: 16px;
  border-right: 1px solid var(--border, #e2e8f0);
  background: var(--surface-muted, #f8fafc);
}
.schema-pane input {
  width: 100%;
  box-sizing: border-box;
}
button,
input {
  border: 1px solid var(--border, #cbd5e1);
  border-radius: 5px;
  padding: 8px 12px;
  background: var(--surface, #fff);
  color: inherit;
  font: inherit;
  font-size: 12px;
}
button {
  cursor: pointer;
}
button:disabled {
  opacity: 0.5;
  cursor: default;
}
button.primary {
  background: #262626;
  color: white;
  border-color: #262626;
}
.schema-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 20px;
}
.column-list {
  padding: 0;
  list-style: none;
}
.column-list li {
  padding: 7px 0;
  border-bottom: 1px solid var(--border, #e2e8f0);
}
.column-list small {
  display: block;
  font-size: 11px;
  color: var(--text-muted, #64748b);
}
.connection {
  display: flex;
  gap: 12px;
  align-items: center;
  flex-wrap: wrap;
  padding: 14px 18px;
  border-bottom: 1px solid var(--border, #e2e8f0);
  font-size: 12px;
}
.query-toolbar {
  padding: 12px 18px;
  display: flex;
  align-items: center;
  gap: 14px;
}
.query-toolbar span {
  font-size: 12px;
  color: var(--text-muted, #64748b);
}
.code-editor {
  display: flex;
  border-block: 1px solid #e5e5e5;
  min-height: 300px;
  background: white;
}
.line-numbers {
  padding: 16px 12px;
  width: 44px;
  flex-shrink: 0;
  box-sizing: border-box;
  text-align: right;
  color: #999;
  background: #fafafa;
  overflow: hidden;
  max-height: 440px;
  font:
    14px/1.8 ui-monospace,
    monospace;
}
.line-numbers span {
  display: block;
}
textarea {
  display: block;
  flex: 1;
  min-width: 0;
  min-height: 300px;
  height: 440px;
  resize: vertical;
  box-sizing: border-box;
  border: 0;
  border-radius: 0;
  padding: 16px;
  font:
    14px/1.8 ui-monospace,
    SFMono-Regular,
    monospace;
  color: #262626;
  background: white;
  tab-size: 2;
  outline-offset: -2px;
}
.result-tabs {
  padding: 0 18px;
  border-bottom: 1px solid var(--border, #e2e8f0);
  display: flex;
  gap: 12px;
}
.result-tabs button {
  border: 0;
  border-radius: 0;
  padding: 12px 4px;
}
.result-tabs .active {
  color: #262626;
  border-bottom: 2px solid #262626;
}
.output {
  padding: 18px;
  min-height: 220px;
}
.execution-context {
  margin-top: 0;
  color: var(--text-muted, #64748b);
  font-size: 11px;
}
.error {
  color: #b42318;
}
.access-panel {
  max-width: 600px;
  padding: 24px;
  border: 1px solid var(--border, #e2e8f0);
  border-radius: 8px;
}
.access-panel label {
  display: block;
  font-size: 13px;
}
.access-panel input {
  display: block;
  width: 100%;
  box-sizing: border-box;
  margin: 8px 0 16px;
}
details {
  margin-top: 16px;
  font-size: 12px;
}
pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.history-entry {
  padding: 12px 0;
  border-bottom: 1px solid var(--border, #e2e8f0);
}
@media (max-width: 900px) {
  .editor-layout {
    grid-template-columns: 1fr;
  }
  .schema-pane {
    border-right: 0;
    border-bottom: 1px solid var(--border, #e2e8f0);
  }
  .sql-editor {
    padding: 12px;
  }
}

.database-tree,
.table-tree {
  list-style: none;
  padding: 0;
  margin: 12px 0;
}
.table-tree {
  margin: 0 0 0 14px;
  border-left: 1px solid #ddd;
  padding-left: 6px;
}
.tree-row {
  display: flex;
  align-items: center;
  gap: 7px;
  width: 100%;
  border: 0;
  background: transparent;
  padding: 9px 5px;
  text-align: left;
  min-width: 0;
}
.tree-row:hover {
  background: #eee;
}
.tree-row.selected {
  background: #e9e9e9;
  font-weight: 600;
}
.tree-row svg {
  width: 18px;
  height: 18px;
  fill: none;
  stroke: currentColor;
  flex-shrink: 0;
}
.tree-name {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}
.tree-row small {
  margin-left: auto;
  color: #777;
  font-size: 10px;
}
.chevron {
  width: 10px;
  flex-shrink: 0;
}
.table-row {
  display: flex;
  align-items: center;
}
.select-table {
  padding: 4px;
  font-size: 10px;
  background: transparent;
}
.column-list {
  margin: 0 0 6px 30px;
}
.column-list li {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 11px;
}
.tree-empty {
  padding: 10px;
  color: #777;
  font-size: 12px;
}
.schema-heading {
  margin-top: 0;
  margin-bottom: 10px;
}
.connection-account {
  margin-left: auto;
  color: #737373;
}
.role-badge {
  font-size: 11px;
  padding: 3px 6px;
  border: 1px solid #ddd;
  border-radius: 4px;
}
kbd {
  font:
    11px ui-monospace,
    monospace;
  color: #777;
}
button:focus-visible {
  outline: 2px solid #444;
  outline-offset: 2px;
}
</style>
