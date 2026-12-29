<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { getDatabaseInstances, getApiErrorMessage } from "../api";
import type { DatabaseInstanceSummary } from "../types";
import InvestigationPage from "./InvestigationPage.vue";
import LongTransactionsPanel from "../components/LongTransactionsPanel.vue";
const route = useRoute();
const router = useRouter();
const databases = ref<DatabaseInstanceSummary[]>([]);
const loading = ref(false);
const error = ref("");
const tab = ref("queries");
const selectedId = computed(() => Number(route.params.databaseId) || undefined);
const selectedDatabase = computed(() =>
  databases.value.find((db) => db.id === selectedId.value),
);
let request = 0;
onUnmounted(() => {
  request++;
});
async function loadDatabases() {
  const current = ++request;
  loading.value = true;
  error.value = "";
  try {
    const list = await getDatabaseInstances();
    if (current === request)
      databases.value = list.filter((db) => db.engine === "MYSQL");
  } catch (failure) {
    if (current === request) error.value = getApiErrorMessage(failure);
  } finally {
    if (current === request) loading.value = false;
  }
}
function selectDatabase(id: number) {
  void router.push(`/analysis/queries/${id}`);
}
onMounted(loadDatabases);
</script>
<template>
  <section class="query-analysis">
    <header>
      <h2>쿼리 분석</h2>
      <el-button :loading="loading" @click="loadDatabases"
        >DB 목록 새로고침</el-button
      >
    </header>
    <el-select
      :model-value="selectedId"
      filterable
      placeholder="분석할 DB 선택"
      aria-label="분석할 데이터베이스"
      :loading="loading"
      @change="selectDatabase"
      ><el-option
        v-for="db in databases"
        :key="db.id"
        :value="db.id"
        :label="`${db.name} (#${db.id})`"
    /></el-select>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-tabs v-if="selectedDatabase" v-model="tab">
      <el-tab-pane label="Slow Query · 실행계획" name="queries"
        ><InvestigationPage v-if="tab === 'queries'" :key="selectedId"
      /></el-tab-pane>
      <el-tab-pane label="장기 실행 트랜잭션" name="transactions"
        ><LongTransactionsPanel
          v-if="tab === 'transactions' && selectedId"
          :key="selectedId"
          :database-id="selectedId"
      /></el-tab-pane>
    </el-tabs>
    <el-empty
      v-else-if="!loading && !error"
      :description="
        selectedId ? '선택한 DB를 찾을 수 없습니다.' : '분석할 DB를 선택하세요.'
      "
    />
  </section>
</template>
<style scoped>
.query-analysis {
  display: grid;
  gap: 20px;
  min-width: 0;
}
header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
}
h2 {
  margin: 0;
  font-size: 20px;
}
.query-analysis > .el-select {
  max-width: 480px;
}
</style>
