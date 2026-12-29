<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { Schema } from "./types";
import {
  buildSelect,
  dateColumn,
  numericColumn,
  readPatterns,
  suggestedPattern,
  supportsPattern,
  type SelectDraft,
} from "./selectBuilder";
const props = defineProps<{
  schema: Schema;
  sql: string;
  disabled?: boolean;
}>();
const emit = defineEmits<{ apply: [sql: string] }>();
const search = ref("");
const draft = ref<SelectDraft>({
  column: "",
  pattern: "range",
  projection: [],
  lower: "",
  upper: "",
  direction: "ASC",
  aggregate: "COUNT",
  aggregateColumn: "",
  limit: 100000,
});
const column = computed(() =>
  props.schema.columns.find((c) => c.name === draft.value.column),
);
const columns = computed(() =>
  props.schema.columns.filter((c) =>
    `${c.name} ${c.columnType}`
      .toLowerCase()
      .includes(search.value.toLowerCase()),
  ),
);
const numeric = computed(() => props.schema.columns.filter(numericColumn));
const inputType = computed(() =>
  column.value && dateColumn(column.value)
    ? column.value.dataType.toLowerCase() === "date"
      ? "date"
      : "datetime-local"
    : "text",
);
const generated = computed(() => {
  try {
    return { sql: buildSelect(props.schema, draft.value), error: "" };
  } catch (error) {
    return { sql: "", error: (error as Error).message };
  }
});
function choose(name: string) {
  const selected = props.schema.columns.find((c) => c.name === name);
  if (!selected) return;
  draft.value.column = name;
  draft.value.pattern = suggestedPattern(selected);
  draft.value.direction = dateColumn(selected) ? "DESC" : "ASC";
  if (dateColumn(selected)) {
    const end = new Date();
    const start = new Date(end.getTime() - 7 * 86400000);
    const length = selected.dataType.toLowerCase() === "date" ? 10 : 16;
    draft.value.lower = start.toISOString().slice(0, length);
    draft.value.upper = end.toISOString().slice(0, length);
  } else {
    draft.value.lower = numericColumn(selected) ? "1" : "";
    draft.value.upper = numericColumn(selected) ? "100000" : "";
  }
}
watch(
  () => props.schema,
  (schema) => {
    search.value = "";
    draft.value.projection = schema.columns.map((c) => c.name);
    draft.value.aggregateColumn =
      schema.columns.find(numericColumn)?.name ?? "";
    const first =
      schema.columns.find((c) =>
        schema.indexes.some(
          (i) => i.name === "PRIMARY" && i.columns[0] === c.name,
        ),
      ) ?? schema.columns.find((c) => supportsPattern(c, suggestedPattern(c)));
    if (first) choose(first.name);
  },
  { immediate: true },
);
function preventImplicitSubmit(event: KeyboardEvent) {
  if ((event.target as HTMLElement).tagName === "INPUT") event.preventDefault();
}
const indexed = (name: string) =>
  props.schema.indexes.some((i) => i.columns[0] === name);
</script>
<template>
  <div class="query-builder" @keydown.enter="preventImplicitSubmit">
    <header>
      <h3>컬럼으로 쿼리 만들기</h3>
      <span>{{ schema.tableName }}</span>
    </header>
    <div class="builder-layout">
      <aside>
        <input
          v-model="search"
          type="search"
          placeholder="컬럼 검색"
          aria-label="조회 컬럼 검색"
          :disabled="disabled"
        />
        <div class="column-picker" aria-label="조회 기준 컬럼">
          <button
            v-for="item in columns"
            :key="item.name"
            type="button"
            :disabled="
              disabled || !supportsPattern(item, suggestedPattern(item))
            "
            :class="{ selected: draft.column === item.name }"
            :aria-pressed="draft.column === item.name"
            @click="choose(item.name)"
          >
            <strong>{{ item.name }}</strong
            ><small>{{ item.columnType }}</small
            ><span v-if="indexed(item.name)" class="index-tag">INDEX</span>
          </button>
          <p v-if="!columns.length" class="hint">검색 결과 없음</p>
        </div>
      </aside>
      <div class="query-options">
        <div class="patterns" aria-label="조회 유형">
          <button
            v-for="pattern in readPatterns"
            :key="pattern.id"
            type="button"
            :disabled="
              disabled || !column || !supportsPattern(column, pattern.id)
            "
            :class="{ selected: draft.pattern === pattern.id }"
            :aria-pressed="draft.pattern === pattern.id"
            :title="pattern.hint"
            @click="draft.pattern = pattern.id"
          >
            {{ pattern.label }}
          </button>
        </div>
        <p class="hint" v-if="column">
          기준 <strong>{{ column.name }}</strong
          ><span v-if="indexed(column.name)"> · 선두 인덱스 컬럼</span>
        </p>
        <div
          v-if="draft.pattern === 'range' || draft.pattern === 'period'"
          class="condition-fields"
        >
          <label
            >{{ draft.pattern === "period" ? "시작일 (포함)" : "시작값 (포함)"
            }}<input
              v-model="draft.lower"
              :type="inputType"
              :disabled="disabled"
              :step="inputType === 'datetime-local' ? 1 : undefined"
          /></label>
          <label
            >{{ draft.pattern === "period" ? "종료일 (제외)" : "종료값 (제외)"
            }}<input
              v-model="draft.upper"
              :type="inputType"
              :disabled="disabled"
              :step="inputType === 'datetime-local' ? 1 : undefined"
          /></label>
        </div>
        <p v-if="draft.pattern === 'period'" class="hint">DB 세션 시간 기준</p>
        <div class="condition-fields">
          <template v-if="draft.pattern === 'group'">
            <label
              >집계<select v-model="draft.aggregate" :disabled="disabled">
                <option value="COUNT">COUNT · 건수</option>
                <option value="SUM">SUM · 합계</option>
                <option value="AVG">AVG · 평균</option>
              </select></label
            >
            <label v-if="draft.aggregate !== 'COUNT'"
              >집계할 컬럼<select
                v-model="draft.aggregateColumn"
                :disabled="disabled"
              >
                <option
                  v-for="item in numeric"
                  :key="item.name"
                  :value="item.name"
                >
                  {{ item.name }}
                </option>
              </select></label
            >
          </template>
          <label v-else
            >정렬<select v-model="draft.direction" :disabled="disabled">
              <option value="ASC">오름차순</option>
              <option value="DESC">내림차순</option>
            </select></label
          >
          <label
            >반환 {{ draft.pattern === "group" ? "그룹" : "행" }} 제한<input
              v-model.number="draft.limit"
              type="number"
              min="1"
              max="1000000"
              :disabled="disabled"
          /></label>
        </div>
        <details v-if="draft.pattern !== 'group'" class="projection">
          <summary>
            반환 컬럼 {{ draft.projection.length }} /
            {{ schema.columns.length }}
          </summary>
          <div class="projection-actions">
            <button
              type="button"
              :disabled="disabled"
              @click="draft.projection = schema.columns.map((c) => c.name)"
            >
              전체 선택</button
            ><button
              type="button"
              :disabled="disabled"
              @click="draft.projection = [draft.column]"
            >
              기준 컬럼만
            </button>
          </div>
          <div class="projection-list">
            <label v-for="item in schema.columns" :key="item.name"
              ><input
                v-model="draft.projection"
                type="checkbox"
                :value="item.name"
                :disabled="disabled"
              />{{ item.name }}</label
            >
          </div>
        </details>
        <p v-if="generated.error" class="validation" role="status">
          {{ generated.error }}
        </p>
        <details
          v-else-if="sql !== generated.sql"
          :open="!sql.trim()"
          class="sql-preview"
        >
          <summary>생성 SQL 미리보기</summary>
          <pre class="generated-sql">{{ generated.sql }}</pre>
        </details>
        <footer>
          <span class="hint">LIMIT은 반환량 제한입니다.</span
          ><button
            class="apply"
            type="button"
            :disabled="disabled || !!generated.error || sql === generated.sql"
            @click="emit('apply', generated.sql)"
          >
            {{ sql.trim() ? "SQL에 적용" : "SQL 만들기" }}
          </button>
        </footer>
      </div>
    </div>
  </div>
</template>
<style scoped>
.query-builder {
  border: 1px solid #ddd;
  border-radius: 8px;
  margin-bottom: 20px;
  overflow: hidden;
  background: #fff;
}
header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 14px 16px;
  background: #fafafa;
  border-bottom: 1px solid #ddd;
}
h3 {
  font-size: 13px;
  margin: 0;
}
header span {
  font: 11px monospace;
  color: #777;
}
.builder-layout {
  display: grid;
  grid-template-columns: 210px minmax(0, 1fr);
}
aside {
  padding: 12px;
  border-right: 1px solid #e5e5e5;
  background: #fafafa;
  min-width: 0;
}
.column-picker {
  max-height: 410px;
  overflow: auto;
  margin-top: 8px;
}
.column-picker button {
  display: grid;
  grid-template-columns: 1fr auto;
  width: 100%;
  text-align: left;
  padding: 10px 8px;
  border: 1px solid transparent;
  background: transparent;
}
.column-picker strong {
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.column-picker small {
  grid-column: 1;
  color: #777;
  font-size: 10px;
  margin-top: 4px;
}
.index-tag {
  font-size: 9px;
  color: #666;
  grid-column: 2;
  grid-row: 1;
}
.column-picker button.selected,
.patterns button.selected {
  border-color: #444;
  background: #ececec;
  color: #222;
}
.query-options {
  padding: 16px;
  min-width: 0;
}
.patterns {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 6px;
}
.patterns button {
  padding: 8px 4px;
  font-size: 11px;
}
.hint {
  font-size: 11px;
  color: #737373;
  line-height: 1.5;
  margin: 10px 0;
}
.condition-fields {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  margin: 12px 0;
}
label {
  display: flex;
  flex-direction: column;
  gap: 6px;
  font-size: 11px;
  font-weight: 500;
  min-width: 0;
}
input,
select,
button {
  font: inherit;
  font-size: 12px;
  border: 1px solid #ccc;
  border-radius: 5px;
  padding: 9px;
  background: white;
  color: #333;
  box-sizing: border-box;
  min-width: 0;
}
input,
select {
  width: 100%;
}
button {
  cursor: pointer;
}
button:disabled {
  opacity: 0.4;
  cursor: default;
}
.projection {
  padding: 10px 0;
  border-block: 1px solid #e5e5e5;
  font-size: 12px;
}
summary {
  cursor: pointer;
}
.projection-actions {
  display: flex;
  gap: 8px;
  margin: 12px 0;
}
.projection-actions button {
  padding: 5px 8px;
  font-size: 11px;
}
.projection-list {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  max-height: 140px;
  overflow: auto;
}
.projection-list label {
  flex-direction: row;
  align-items: center;
}
.projection-list input {
  width: 14px;
  accent-color: #333;
}
.sql-preview {
  margin: 14px 0;
  font-size: 12px;
}
.generated-sql {
  font:
    12px/1.7 ui-monospace,
    monospace;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  padding: 12px;
  background: #fafafa;
  border: 1px solid #e5e5e5;
  border-radius: 5px;
  margin: 14px 0 10px;
}
.validation {
  font-size: 12px;
  color: #b45309;
}
footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
}
.apply {
  background: #333;
  color: white;
  border-color: #333;
  font-weight: 600;
}
button:focus-visible,
input:focus-visible,
select:focus-visible,
summary:focus-visible {
  outline: 2px solid #444;
  outline-offset: 2px;
}
@media (max-width: 750px) {
  .builder-layout {
    grid-template-columns: 1fr;
  }
  aside {
    border-right: 0;
    border-bottom: 1px solid #ddd;
  }
  .column-picker {
    max-height: 160px;
  }
  .patterns {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>
