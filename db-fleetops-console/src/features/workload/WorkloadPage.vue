<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useWorkload } from "./useWorkload";
import {
  activeRuntime,
  editableColumns,
  metric,
  ruleKinds,
  stateLabel,
} from "./workloadForm";
import { ruleLabels } from "./workloadPresentation";
import SelectQueryBuilder from "./SelectQueryBuilder.vue";
import SelectExplain from "./SelectExplain.vue";
import WorkloadHistory from "./WorkloadHistory.vue";
import WorkloadSchema from "./WorkloadSchema.vue";
const {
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
  initialize,
} = useWorkload();
onMounted(initialize);
const activeTab = ref("setup");
const running = computed(() =>
  history.value.filter(
    (run) => run.clusterId === clusterId.value && activeRuntime(run),
  ),
);
watch(
  () => running.value[0]?.id,
  (id) => {
    if (id) activeTab.value = "history";
  },
);

const optionFields = computed(
  () =>
    [
      {
        key: "concurrency",
        label: "동시 연결",
        max: 32,
        hint: "동시에 실행할 요청 수",
      },
      {
        key: "tps",
        label: operation.value === "SELECT" ? "목표 QPS" : "목표 TPS",
        max: 5000,
        hint: "초당 생성할 요청 수",
      },
      {
        key: "durationSeconds",
        label: "실행 시간 (초)",
        max: 300,
        hint: "새 요청을 생성하는 시간",
      },
      {
        key: "rowsPerTransaction",
        label: "트랜잭션당 행",
        max: 100,
        hint: "한 트랜잭션에 묶을 INSERT 행 수",
      },
    ] as const,
);
const visibleOptions = computed(() =>
  optionFields.value.filter(
    (f) => operation.value !== "SELECT" || f.key !== "rowsPerTransaction",
  ),
);
</script>
<template>
  <main class="workload-page">
    <header class="page-heading">
      <div>
        <h1>모의 테스트</h1>
      </div>
      <RouterLink
        :to="{
          path: '/sql-editor',
          query: {
            databaseId: clusters.find((c) => c.clusterId === clusterId)
              ?.primaryDatabaseId,
          },
        }"
        >SQL Editor에서 DB 권한 확인</RouterLink
      >
    </header>
    <p v-if="error" role="alert" class="error">{{ error }}</p>
    <p v-if="historyError" role="alert" class="error">
      실행 상태 조회 실패: {{ historyError }} · 상태가 확인될 때까지 새 실행을
      제한합니다.
    </p>
    <button v-if="unresolvedStart" :disabled="starting" @click="start">
      같은 실행 요청으로 접수 확인
    </button>
    <nav class="page-tabs" aria-label="모의 테스트 화면">
      <button
        :class="{ active: activeTab === 'setup' }"
        :aria-pressed="activeTab === 'setup'"
        @click="activeTab = 'setup'"
      >
        새 테스트
      </button>
      <button
        :class="{ active: activeTab === 'history' }"
        :aria-pressed="activeTab === 'history'"
        @click="activeTab = 'history'"
      >
        실행 이력
        <span v-if="running.length">· {{ running.length }}개 실행 중</span>
      </button>
    </nav>
    <div v-show="activeTab === 'setup'" class="test-setup">
      <section class="setup-section">
        <h2><span class="step-number">1</span> 대상과 스키마</h2>
        <fieldset :disabled="locked">
          <div class="fields">
            <label
              >실행 유형<select v-model="operation" :disabled="busy">
                <option value="INSERT">INSERT</option>
                <option value="SELECT">SELECT</option>
              </select></label
            >
            <label v-if="operation === 'SELECT'"
              >접속 대상<select v-model="target" :disabled="busy">
                <option value="WRITE_ENDPOINT">쓰기 엔드포인트</option>
                <option value="READ_ENDPOINT">읽기 엔드포인트</option>
                <option value="REPLICA">특정 Replica</option>
              </select></label
            >
            <label v-if="operation === 'SELECT' && target === 'REPLICA'"
              >Replica<select v-model="replicaInstanceId" :disabled="busy">
                <option value="">선택</option>
                <option
                  v-for="(replica, index) in replicas"
                  :key="replica.instanceId"
                  :value="replica.instanceId"
                >
                  Replica {{ index + 1 }} · {{ replica.state }}
                </option>
              </select></label
            >
          </div>
          <div class="fields target-fields">
            <label
              >클러스터<el-select
                v-model="clusterId"
                filterable
                :disabled="busy || locked"
                placeholder="클러스터 검색"
                aria-label="클러스터 선택"
              >
                <el-option
                  v-for="cluster in clusters"
                  :key="cluster.clusterId"
                  :value="cluster.clusterId"
                  :label="`DB #${cluster.primaryDatabaseId} 클러스터`"
                /> </el-select
            ></label>
            <label
              >데이터베이스<el-select
                v-model="databaseName"
                filterable
                :disabled="busy || locked || !databases.length"
                :loading="inspecting && !databaseName"
                placeholder="DB 검색"
                aria-label="데이터베이스 선택"
              >
                <el-option
                  v-for="database in databases"
                  :key="database"
                  :value="database"
                  :label="database"
                /> </el-select
            ></label>
            <label
              >테이블<el-select
                v-model="tableName"
                filterable
                :disabled="busy || locked || !tables.length"
                :loading="inspecting && !!databaseName && !tableName"
                placeholder="테이블 검색"
                aria-label="테이블 선택"
              >
                <el-option
                  v-for="table in tables"
                  :key="table.name"
                  :value="table.name"
                  :label="table.name"
                /> </el-select
            ></label>
          </div>
        </fieldset>
        <div class="metadata-status" aria-live="polite">
          <span v-if="inspecting"
            >{{
              tableName ? "스키마" : databaseName ? "테이블" : "데이터베이스"
            }}
            불러오는 중…</span
          >
          <span v-else-if="schema"
            >{{ schema.databaseName }} / {{ schema.tableName }} ·
            {{ schema.columns.length }}개 컬럼</span
          >
          <button
            v-if="clusterId"
            class="refresh-metadata"
            :disabled="
              busy ||
              locked ||
              (operation === 'SELECT' &&
                target === 'REPLICA' &&
                !replicaInstanceId)
            "
            @click="inspect"
          >
            새로고침
          </button>
        </div>
        <WorkloadSchema
          v-if="schema && operation === 'INSERT'"
          :schema="schema"
        />
      </section>
      <section v-if="operation === 'SELECT' ? !!databaseName : !!schema">
        <h2>
          <span class="step-number">2</span>
          {{
            operation === "SELECT" ? "조회 SQL과 실행량" : "생성 규칙과 실행량"
          }}
        </h2>
        <p v-if="operation === 'INSERT'" class="section-description">
          컬럼별 값을 정한 다음 부하를 설정하세요. 기존 데이터는 자동으로
          피하거나 덮어쓰지 않습니다.
        </p>
        <form @submit.prevent="makePreview">
          <fieldset :disabled="locked || busy">
            <template v-if="operation === 'SELECT'">
              <SelectQueryBuilder
                v-if="schema"
                :schema="schema"
                :sql="query"
                :disabled="locked || busy"
                @apply="query = $event"
              />
              <label
                >SELECT<textarea
                  v-model="query"
                  class="query-input"
                  rows="8"
                  spellcheck="false"
                  required
                  placeholder="SELECT ... FROM ..."
                />
              </label>
              <label
                >쿼리 제한 시간 (초)<input
                  v-model.number="queryTimeoutSeconds"
                  type="number"
                  min="1"
                  max="30"
                  required
              /></label>
              <p>
                결과를 끝까지 읽어 집계합니다. 검증 시 일반 EXPLAIN으로 실행
                계획을 확인합니다.
              </p>
            </template>
            <template v-if="operation === 'INSERT' && schema">
              <div
                v-for="(rule, index) in rules"
                :key="rule.column"
                class="rule"
              >
                <div class="rule-column">
                  <strong>{{ rule.column }}</strong
                  ><code>{{ editableColumns(schema)[index]?.columnType }}</code>
                </div>
                <label
                  >생성 방식<select v-model="rule.kind">
                    <option
                      v-for="kind in ruleKinds(editableColumns(schema)[index]!)"
                      :key="kind"
                      :value="kind"
                    >
                      {{ ruleLabels[kind] }}
                    </option>
                  </select></label
                >
                <label v-if="rule.kind === 'CONSTANT'"
                  >값<input v-model="rule.value" type="text"
                /></label>
                <template v-if="rule.kind === 'SEQUENCE'"
                  ><label
                    >시작<input
                      v-model="rule.start"
                      type="text"
                      required /></label
                  ><label
                    >증가값<input
                      v-model="rule.step"
                      type="text"
                      required /></label
                ></template>
                <template
                  v-if="['INTEGER', 'DECIMAL', 'DATE'].includes(rule.kind)"
                  ><label
                    >최솟값<input
                      v-model="rule.min"
                      type="text"
                      required
                      :placeholder="
                        rule.kind === 'DATE' ? '2026-01-01T00:00:00Z' : ''
                      " /></label
                  ><label
                    >최댓값<input
                      v-model="rule.max"
                      type="text"
                      required
                      :placeholder="
                        rule.kind === 'DATE' ? '2026-12-31T00:00:00Z' : ''
                      " /></label
                ></template>
                <label v-if="rule.kind === 'CHOICE'"
                  >선택 값 (한 줄에 하나)<textarea
                    :value="rule.values?.join('\n')"
                    required
                    @input="
                      rule.values = (
                        $event.target as HTMLTextAreaElement
                      ).value.split('\n')
                    "
                  />
                </label>
                <label v-if="rule.kind === 'TEMPLATE'"
                  >템플릿<input v-model="rule.template" type="text" required
                /></label>
                <label
                  v-if="
                    editableColumns(schema)[index]?.nullable &&
                    !['NULL', 'DEFAULT'].includes(rule.kind)
                  "
                  >NULL 비율 (%)<input
                    v-model.number="rule.nullPercent"
                    type="number"
                    min="0"
                    max="100"
                    step="1"
                    required
                /></label>
              </div>
              <p>
                정수·소수 값은 문자열로 보존합니다. DATE 범위는 RFC3339로
                입력하며 결과 시간은 UTC입니다. 템플릿의 {runId}는 실제 실행 시
                새 실행 ID로 바뀝니다.
              </p>
              <div v-for="fk in schema.foreignKeys" :key="fk.name" class="rule">
                <label
                  >{{ fk.name }} · {{ fk.columns.join(", ") }} →
                  {{ fk.referencedSchema }}.{{ fk.referencedTable }} ({{
                    fk.referencedColumns.join(", ")
                  }})<textarea
                    v-model="fkInputs[fk.name]"
                    required
                    placeholder='[["기존 키 1", "기존 키 2"]]'
                  />
                </label>
              </div>
              <p v-if="schema.foreignKeys?.length">
                FK는 기존 참조 행의 값을 컬럼 순서대로 문자열 JSON 튜플 배열로
                입력하세요. FK 컬럼에는 개별 생성 규칙을 적용하지 않습니다.
              </p>
              <h3 class="form-subheading">부하 설정</h3>
            </template>
            <div class="fields load-fields">
              <label v-for="field in visibleOptions" :key="field.key"
                >{{ field.label
                }}<input
                  v-model.number="options[field.key]"
                  type="number"
                  min="1"
                  :max="field.max"
                  step="1"
                  required
                /><small>{{ field.hint }} · 1–{{ field.max }}</small></label
              ><label v-if="operation === 'INSERT'"
                >난수 seed<input
                  v-model.number="options.seed"
                  type="number"
                  min="-9007199254740991"
                  max="9007199254740991"
                  step="1"
                  required
              /></label>
            </div>
            <p class="load-summary">
              목표 {{ metric(options.tps * options.durationSeconds) }} 요청 ·
              {{ options.durationSeconds }}초<template
                v-if="operation === 'INSERT'"
              >
                · 최대
                {{
                  metric(
                    options.tps *
                      options.durationSeconds *
                      options.rowsPerTransaction,
                  )
                }}행 삽입</template
              >
            </p>
            <button
              class="primary"
              type="submit"
              :disabled="
                operation === 'INSERT' && !!schema?.blockedReasons?.length
              "
            >
              {{
                operation === "SELECT"
                  ? "SQL 검증 · EXPLAIN"
                  : "SQL·10행 미리보기"
              }}
            </button>
          </fieldset>
        </form>
      </section>
      <section v-if="preview">
        <h2><span class="step-number">3</span> 미리보기와 실행</h2>
        <p aria-live="polite">
          {{ stateLabel(preview) }}
          <RouterLink :to="`/jobs/${preview.jobId}`">작업 보기</RouterLink>
        </p>
        <ul class="error">
          <li v-for="reason in preview.result?.blockedReasons" :key="reason">
            {{ reason }}
          </li>
          <li
            v-for="reason in preview.result?.schema?.blockedReasons"
            :key="reason"
          >
            {{ reason }}
          </li>
        </ul>
        <template v-if="preview.state === 'SUCCEEDED'">
          <pre>{{ preview.result?.sql }}</pre>
          <SelectExplain
            v-if="operation === 'SELECT'"
            :plan="preview.result?.explain"
            :error="preview.result?.explainError"
          />
          <p>
            예상 요청 {{ metric(preview.result?.estimatedTransactions)
            }}<template v-if="operation === 'INSERT'">
              · 예상 행 {{ metric(preview.result?.estimatedRows) }}</template
            >
          </p>
          <div v-if="operation === 'INSERT'" class="table-scroll">
            <table>
              <thead>
                <tr>
                  <th
                    v-for="column in Object.keys(
                      preview.result?.rows?.[0] ?? {},
                    )"
                    :key="column"
                  >
                    {{ column }}
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(row, index) in preview.result?.rows?.slice(0, 10)"
                  :key="index"
                >
                  <td
                    v-for="column in Object.keys(
                      preview.result?.rows?.[0] ?? {},
                    )"
                    :key="column"
                  >
                    {{ row[column] === null ? "NULL" : row[column] }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <label class="confirmation"
            ><input v-model="confirmed" type="checkbox" />
            {{
              operation === "SELECT"
                ? "선택한 대상에 조회 부하를 실행합니다."
                : "실제 데이터를 삽입하며 자동 정리되지 않음을 확인했습니다."
            }}
          </label>
          <button class="primary" :disabled="!ready" @click="start">
            {{
              operation === "SELECT" ? "SELECT 부하 실행" : "실제 INSERT 실행"
            }}
          </button>
        </template>
      </section>
    </div>
    <WorkloadHistory
      v-show="activeTab === 'history'"
      :history="history"
      :cluster-id="clusterId"
      @stop="stop"
    />
  </main>
</template>
<style scoped>
.query-input {
  font:
    13px/1.7 ui-monospace,
    monospace;
  min-height: 180px;
  width: 100%;
  box-sizing: border-box;
}
.workload-page {
  display: grid;
  gap: 24px;
  width: 100%;
  max-width: 1280px;
  margin: 0 auto;
  min-width: 0;
  color: var(--text, #262626);
}
.page-heading {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 4px 0;
}
.page-heading > p {
  flex-basis: 100%;
  margin: 0;
  color: #737373;
}
.page-heading > a {
  font-size: 13px;
  font-weight: 600;
}
.eyebrow {
  font-size: 10px;
  letter-spacing: 0.1em;
  color: #737373;
  font-weight: 700;
}
h1 {
  font-size: 26px;
  margin: 6px 0;
}
h2 {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 17px;
  margin: 0 0 12px;
  font-weight: 650;
}
.step-number {
  display: inline-grid;
  place-items: center;
  width: 26px;
  height: 26px;
  background: #f2f2f2;
  color: #333333;
  border-radius: 6px;
  font-size: 13px;
}
.history-count {
  font-size: 12px;
  color: #737373;
  font-weight: 400;
}
section {
  min-width: 0;
  padding: 24px;
  background: var(--surface, #fff);
  border: 1px solid var(--border, #dedede);
  border-radius: 10px;
}
.section-description {
  color: #737373;
  margin: 0 0 24px;
}
fieldset {
  border: 0;
  margin: 0;
  padding: 0;
  min-width: 0;
}
.fields {
  display: grid;
  gap: 16px;
  margin-bottom: 20px;
  grid-template-columns: repeat(auto-fit, minmax(min(210px, 100%), 1fr));
}
.target-fields {
  grid-template-columns: 1.3fr 1fr 1fr;
}
.rule {
  display: grid;
  grid-template-columns: 160px repeat(auto-fit, minmax(150px, 1fr));
  gap: 16px;
  align-items: start;
  padding: 18px 0;
  border-bottom: 1px solid var(--border, #dedede);
}
.rule-column {
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 4px;
  overflow-wrap: anywhere;
}
.rule-column strong {
  font-size: 14px;
}
.rule-column code {
  font-size: 11px;
  color: #737373;
}
.form-subheading {
  font-size: 14px;
  margin: 28px 0 16px;
}
label {
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: 12px;
  font-weight: 600;
  min-width: 0;
}
label small {
  font-weight: 400;
  line-height: 1.5;
  color: #737373;
  font-size: 11px;
}
input,
select,
textarea,
button {
  font: inherit;
  box-sizing: border-box;
  border: 1px solid #94a3b8;
  border-radius: 6px;
  background: var(--surface, #fff);
  color: inherit;
}
input,
select,
textarea {
  width: 100%;
  min-width: 0;
  padding: 10px 12px;
  font-size: 13px;
  min-height: 40px;
}
select {
  padding-right: 30px;
  text-overflow: ellipsis;
}
textarea {
  resize: vertical;
  min-height: 86px;
  font:
    12px/1.5 ui-monospace,
    monospace;
}
input:focus-visible,
select:focus-visible,
textarea:focus-visible,
button:focus-visible,
a:focus-visible {
  outline: 2px solid #303030;
  outline-offset: 3px;
}
input:disabled,
select:disabled,
textarea:disabled {
  background: #f5f5f5;
  color: #737373;
  border-color: #d4d4d4;
  cursor: not-allowed;
}
button {
  padding: 10px 16px;
  cursor: pointer;
  font-size: 13px;
  font-weight: 600;
  min-height: 40px;
}
button.primary {
  background: #303030;
  color: white;
  border-color: #303030;
}
button.secondary {
  border-color: #94a3b8;
}
button:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.load-summary {
  padding: 14px 16px;
  background: #fafafa;
  border: 1px solid var(--border, #dedede);
  border-radius: 6px;
  font-variant-numeric: tabular-nums;
}
.error {
  color: var(--danger, #b42318);
  overflow-wrap: anywhere;
}
.table-scroll {
  overflow: auto;
  max-width: 100%;
  overscroll-behavior: contain;
}
table {
  border-collapse: collapse;
  width: 100%;
  font-size: 13px;
}
th,
td {
  padding: 11px 12px;
  text-align: left;
  border-bottom: 1px solid var(--border, #dedede);
  white-space: nowrap;
}
th {
  background: #fafafa;
  font-size: 12px;
}
pre {
  overflow: auto;
  background: #fafafa;
  padding: 16px;
  border-radius: 6px;
  font-size: 12px;
  line-height: 1.7;
}
p {
  line-height: 1.7;
  font-size: 13px;
}
.confirmation {
  display: flex;
  flex-direction: row;
  align-items: flex-start;
  gap: 10px;
  margin: 20px 0;
  font-weight: 400;
  line-height: 1.7;
  overflow-wrap: anywhere;
}
.confirmation input {
  width: 16px;
  min-height: 16px;
  flex: 0 0 16px;
  accent-color: #303030;
  margin-top: 3px;
}
code {
  overflow-wrap: anywhere;
}
@media (hover: hover) {
  button:not(:disabled):hover {
    filter: brightness(0.96);
  }
}
@media (max-width: 800px) {
  .target-fields,
  .rule {
    grid-template-columns: 1fr 1fr;
  }
  .rule-column {
    grid-column: 1/-1;
  }
  section {
    padding: 18px;
  }
}
@media (max-width: 520px) {
  .target-fields,
  .rule {
    grid-template-columns: 1fr;
  }
  section {
    padding: 14px;
  }
}
.metadata-status {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  min-height: 32px;
  margin: 0 0 12px;
  font-size: 12px;
  color: #737373;
}
.refresh-metadata {
  margin-left: auto;
  padding: 4px 8px;
  min-height: 28px;
  font-size: 11px;
  border-color: #ddd;
}
.target-fields :deep(.el-select__wrapper) {
  min-height: 40px;
  border-radius: 6px;
  box-shadow: 0 0 0 1px #b5b5b5 inset;
}
.page-tabs {
  display: flex;
  gap: 20px;
  border-bottom: 1px solid #ddd;
}
.page-tabs button {
  border: 0;
  border-bottom: 2px solid transparent;
  border-radius: 0;
  background: transparent;
  padding: 12px 4px;
  color: #777;
}
.page-tabs button.active {
  color: #262626;
  border-bottom-color: #262626;
}
.page-tabs span {
  font-size: 11px;
  color: #b45309;
}
.test-setup {
  display: grid;
  gap: 20px;
  min-width: 0;
}
</style>
