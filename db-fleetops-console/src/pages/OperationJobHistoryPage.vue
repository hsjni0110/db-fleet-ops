<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from "vue";
import { useRouter } from "vue-router";
import {
  getOperationJobs,
  getDatabaseInstances,
  getApiErrorMessage,
} from "../api";
import type { OperationJobResponse, DatabaseInstanceSummary } from "../types";
import { operationalLabel } from "../labels";
import { filterJobHistory } from "../features/operation-jobs/jobHistory";
import OperationJobTable from "../components/OperationJobTable.vue";
const router = useRouter();
const jobs = ref<OperationJobResponse[]>([]);
const databases = ref<DatabaseInstanceSummary[]>([]);
const query = ref("");
const type = ref("");
const status = ref("");
const page = ref(1);
const size = ref(20);
const loading = ref(false);
const error = ref("");
let request = 0;
onUnmounted(() => {
  request++;
});
const filtered = computed(() =>
  filterJobHistory(
    jobs.value,
    databases.value,
    query.value,
    type.value,
    status.value,
  ),
);
const rows = computed(() =>
  filtered.value.slice((page.value - 1) * size.value, page.value * size.value),
);
const types = computed(() =>
  [...new Set(jobs.value.map((job) => job.jobType))].sort(),
);
watch([query, type, status, size], () => {
  page.value = 1;
});
watch(filtered, (value) => {
  page.value = Math.min(
    page.value,
    Math.max(1, Math.ceil(value.length / size.value)),
  );
});
async function load() {
  const id = ++request;
  loading.value = true;
  error.value = "";
  try {
    const [history, assets] = await Promise.all([
      getOperationJobs(),
      getDatabaseInstances(),
    ]);
    if (id !== request) return;
    jobs.value = history;
    databases.value = assets;
  } catch (failure) {
    if (id === request) error.value = getApiErrorMessage(failure);
  } finally {
    if (id === request) loading.value = false;
  }
}
onMounted(load);
</script>
<template>
  <section class="history">
    <header>
      <h2>작업 이력</h2>
      <el-button :loading="loading" @click="load">새로고침</el-button>
    </header>
    <form class="filters" @submit.prevent>
      <el-input
        v-model="query"
        clearable
        placeholder="작업 번호, DB 이름, 요청자, 오류 검색"
        aria-label="작업 검색"
      />
      <el-select
        v-model="type"
        clearable
        placeholder="모든 작업 유형"
        aria-label="작업 유형 필터"
        ><el-option
          v-for="item in types"
          :key="item"
          :value="item"
          :label="operationalLabel(item)"
      /></el-select>
      <el-select
        v-model="status"
        clearable
        placeholder="모든 상태"
        aria-label="작업 상태 필터"
        ><el-option
          v-for="item in [
            'QUEUED',
            'RUNNING',
            'SUCCEEDED',
            'FAILED',
            'CANCELLED',
            'TIMED_OUT',
          ]"
          :key="item"
          :value="item"
          :label="operationalLabel(item)"
      /></el-select>
    </form>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <p class="count">{{ filtered.length.toLocaleString() }}건 · 최신순</p>
    <OperationJobTable
      v-loading="loading"
      :jobs="rows"
      :databases="databases"
      @refresh-job="load"
      @view-job-detail="router.push(`/jobs/${$event.jobId}`)"
    />
    <el-pagination
      v-model:current-page="page"
      v-model:page-size="size"
      :page-sizes="[10, 20, 50]"
      :total="filtered.length"
      layout="total, sizes, prev, pager, next"
    />
  </section>
</template>
<style scoped>
.history {
  display: grid;
  gap: 20px;
  min-width: 0;
}
header {
  display: flex;
  justify-content: space-between;
  align-items: center;
}
h2 {
  font-size: 20px;
  margin: 0;
}
.filters {
  display: grid;
  grid-template-columns: minmax(180px, 1fr) 190px 160px;
  gap: 12px;
}
.count {
  margin: 0;
  color: #666;
  font-size: 13px;
}
@media (max-width: 800px) {
  .filters {
    grid-template-columns: 1fr;
  }
}
</style>
