<script setup lang="ts">
import { computed, ref, watch } from "vue";
import type { Workload } from "./types";
import { activeRuntime, stateLabel } from "./workloadForm";
import {
  formatMetric,
  formatRunTime,
  runOutcome,
} from "./workloadPresentation";
import WorkloadResult from "./WorkloadResult.vue";
const props = defineProps<{ history: Workload[]; clusterId: string }>();
defineEmits<{ stop: [workload: Workload] }>();
const search = ref("");
const status = ref("all");
const page = ref(1);
const selectedId = ref("");
const PAGE_SIZE = 8;
const runs = computed(() =>
  props.history.filter(
    (run) => !props.clusterId || run.clusterId === props.clusterId,
  ),
);
const active = computed(() => runs.value.filter(activeRuntime));
const completed = computed(() =>
  runs.value.filter((run) => !activeRuntime(run)),
);
const filtered = computed(() =>
  completed.value
    .filter((run) => {
      const failed =
        run.state === "FAILED" ||
        run.state === "REQUIRES_INSPECTION" ||
        (run.result?.failed ?? 0) > 0 ||
        (run.result?.unknown ?? 0) > 0;
      return (
        (status.value === "all" ||
          (status.value === "issues" ? failed : !failed)) &&
        `${run.spec.operation ?? "INSERT"} ${run.spec.databaseName ?? ""} ${run.spec.tableName ?? ""} ${run.spec.query ?? ""}`
          .toLowerCase()
          .includes(search.value.trim().toLowerCase())
      );
    })
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt)),
);
const pages = computed(() =>
  Math.max(1, Math.ceil(filtered.value.length / PAGE_SIZE)),
);
const visible = computed(() =>
  filtered.value.slice((page.value - 1) * PAGE_SIZE, page.value * PAGE_SIZE),
);
const selected = computed(() =>
  completed.value.find((run) => run.id === selectedId.value),
);
watch([search, status, () => props.clusterId], () => {
  page.value = 1;
  selectedId.value = "";
});
watch(page, () => {
  selectedId.value = "";
});
watch(pages, (value) => {
  page.value = Math.min(page.value, value);
});
</script>
<template>
  <section class="history" aria-label="실행 이력">
    <div v-if="active.length" class="active-runs">
      <h2>
        실행 중 <small>{{ active.length }}</small>
      </h2>
      <WorkloadResult
        v-for="run in active"
        :key="run.id"
        :workload="run"
        @stop="$emit('stop', $event)"
      />
    </div>
    <header>
      <h2>
        실행 이력 <small>{{ completed.length }}</small>
      </h2>
      <div class="filters">
        <input
          v-model="search"
          type="search"
          placeholder="DB · 테이블 · SQL 검색"
          aria-label="실행 이력 검색"
        />
        <select v-model="status" aria-label="실행 이력 상태">
          <option value="all">전체 결과</option>
          <option value="issues">실패·미확정 포함</option>
          <option value="success">오류 없음</option>
        </select>
      </div>
    </header>
    <div class="history-table">
      <table>
        <thead>
          <tr>
            <th>실행 시각</th>
            <th>유형 / 대상</th>
            <th>결과</th>
            <th>처리량</th>
            <th>p95</th>
            <th>실패</th>
            <th></th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="run in visible"
            :key="run.id"
            :class="{ selected: selectedId === run.id }"
          >
            <td>{{ formatRunTime(run.createdAt) }}</td>
            <td>
              <strong>{{ run.spec.operation ?? "INSERT" }}</strong
              ><span
                >{{ run.spec.databaseName
                }}{{ run.spec.tableName ? "." + run.spec.tableName : "" }}</span
              >
            </td>
            <td>{{ runOutcome(run) || stateLabel(run) }}</td>
            <td>
              {{
                formatMetric(
                  run.spec.operation === "SELECT"
                    ? run.result?.actualQps
                    : run.result?.actualTps,
                  true,
                )
              }}
              <small>{{
                run.spec.operation === "SELECT" ? "QPS" : "TPS"
              }}</small>
            </td>
            <td>{{ formatMetric(run.result?.p95Millis) }} <small>ms</small></td>
            <td :class="{ failed: (run.result?.failed ?? 0) > 0 }">
              {{ formatMetric(run.result?.failed) }}
            </td>
            <td>
              <button
                :aria-expanded="selectedId === run.id"
                :aria-label="`${formatRunTime(run.createdAt)} 실행 상세`"
                @click="selectedId = selectedId === run.id ? '' : run.id"
              >
                {{ selectedId === run.id ? "닫기" : "상세" }}
              </button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-if="!filtered.length" class="empty">
      {{ completed.length ? "검색 결과 없음" : "완료된 실행 없음" }}
    </p>
    <nav v-if="pages > 1" aria-label="실행 이력 페이지">
      <button :disabled="page === 1" @click="page--">이전</button
      ><span>{{ page }} / {{ pages }}</span
      ><button :disabled="page === pages" @click="page++">다음</button>
    </nav>
    <div v-if="selected" class="selected-result" aria-label="선택한 실행 상세">
      <WorkloadResult :workload="selected" @stop="$emit('stop', $event)" />
    </div>
  </section>
</template>
<style scoped>
.history {
  padding: 24px;
  background: #fff;
  border: 1px solid #dedede;
  border-radius: 10px;
  min-width: 0;
}
header {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 16px;
}
h2 {
  font-size: 17px;
  margin: 0;
}
h2 small {
  font-size: 12px;
  color: #777;
  margin-left: 6px;
}
.filters {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}
input,
select,
button {
  font: inherit;
  font-size: 12px;
  border: 1px solid #d4d4d4;
  border-radius: 5px;
  background: white;
  padding: 9px 12px;
  color: #333;
}
input {
  width: 240px;
  max-width: 100%;
}
button {
  cursor: pointer;
}
button:disabled {
  opacity: 0.4;
  cursor: default;
}
input:focus-visible,
select:focus-visible,
button:focus-visible {
  outline: 2px solid #444;
  outline-offset: 2px;
}
.history-table {
  overflow: auto;
}
table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
}
th,
td {
  text-align: left;
  padding: 12px;
  border-bottom: 1px solid #e5e5e5;
  white-space: nowrap;
}
th {
  font-size: 11px;
  font-weight: 500;
  color: #777;
  background: #fafafa;
}
td strong,
td span {
  display: block;
}
td span {
  margin-top: 5px;
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
}
td small {
  color: #777;
}
.selected {
  background: #f5f5f5;
}
.failed {
  color: #b42318;
}
.empty {
  font-size: 13px;
  color: #777;
  padding: 18px 0;
}
nav {
  display: flex;
  justify-content: flex-end;
  align-items: center;
  gap: 15px;
  margin-top: 16px;
  font-size: 12px;
}
.selected-result {
  margin-top: 20px;
}
.active-runs {
  margin-bottom: 24px;
}
.active-runs h2 {
  margin-bottom: 12px;
}
</style>
