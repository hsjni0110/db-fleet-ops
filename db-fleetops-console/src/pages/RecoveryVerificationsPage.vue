<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { getDatabaseInstances, getApiErrorMessage } from '../api';
import { getRecoveries } from '../api/recoveryApi';
import type { RecoveryRun } from '../api/recoveryApi';
import type { DatabaseInstanceSummary } from '../types';

const route = useRoute(), router = useRouter();
const databases = ref<DatabaseInstanceSummary[]>([]);
const databaseId = ref<number | null>(null);
const runs = ref<RecoveryRun[]>([]);
const loading = ref(false), error = ref('');
let requestSequence = 0;
const results = computed(() => runs.value.filter(run => run.candidateId));
const purposeName = (purpose: string) => ({ INSPECT: '오류 이전 데이터 확인', CORRECT_CURRENT: '현재 DB의 오류 수정', RESUME_SERVICE: '새 DB로 서비스 재개' }[purpose] ?? purpose);
const statusName = (status: string) => ({ RESTORING: '검증 대기', REPLAYING: '검증 대기', VERIFYING: '검증 중', PASSED: '검증 통과', APPROVED: '검증 통과 / 전환 승인', DATA_FAILED: '데이터 불일치', CHECK_ERROR: '검증 실행 오류', EXECUTION_FAILED: '미실행 / 복구 중단', STALE: '검증 무효' }[status] ?? status);
const time = (value: string) => new Date(value).toLocaleString('ko-KR', { hour12: false });
async function loadResults() {
  const sequence = ++requestSequence;
  runs.value = []; error.value = '';
  if (!databaseId.value) return;
  loading.value = true;
  try {
    const response = await getRecoveries(databaseId.value);
    if (sequence === requestSequence) runs.value = response;
  } catch (e) {
    if (sequence === requestSequence) error.value = getApiErrorMessage(e);
  } finally {
    if (sequence === requestSequence) loading.value = false;
  }
}
watch(databaseId, () => {
  router.replace({ query: databaseId.value ? { databaseId: databaseId.value } : {} });
  loadResults();
});
onMounted(async () => {
  loading.value = true;
  try {
    databases.value = (await getDatabaseInstances()).filter(db => db.engine === 'MYSQL' && db.status === 'ACTIVE');
    const requested = Number(route.query.databaseId);
    databaseId.value = databases.value.find(db => db.id === requested)?.id ?? databases.value[0]?.id ?? null;
  } catch (e) { error.value = getApiErrorMessage(e); }
  finally { if (!databaseId.value) loading.value = false; }
});
</script>

<template>
  <section class="page-stack">
    <el-card shadow="never">
      <template #header><div class="card-header"><span>복구 검증 결과</span><el-button :disabled="!databaseId" :loading="loading" @click="loadResults">새로고침</el-button></div></template>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="대상 DB">
          <el-select v-model="databaseId" placeholder="DB 선택" :loading="loading" :disabled="!databases.length" class="database-select">
            <el-option v-for="db in databases" :key="db.id" :value="db.id" :label="db.name" />
          </el-select>
        </el-form-item>
      </el-form>
      <el-alert v-if="error" type="error" :title="error" :closable="false" show-icon />
      <el-table v-loading="loading" :data="results" empty-text="복구 검증 이력 없음">
        <el-table-column prop="id" label="복구 번호" width="100" />
        <el-table-column label="생성 시각" min-width="180"><template #default="{row}">{{ time(row.createdAt) }}</template></el-table-column>
        <el-table-column label="복구 목적" min-width="160"><template #default="{row}">{{ purposeName(row.purpose) }}</template></el-table-column>
        <el-table-column label="검증 상태" min-width="170"><template #default="{row}">{{ statusName(row.status) }}</template></el-table-column>
        <el-table-column label="결과" min-width="260"><template #default="{row}">{{ row.summary }}</template></el-table-column>
        <el-table-column label="상세" width="100"><template #default="{row}"><RouterLink :to="`/verifications/recovery/${row.databaseId}/${row.id}`">검증 결과</RouterLink></template></el-table-column>
      </el-table>
    </el-card>
  </section>
</template>
<style scoped>
.database-select { width: min(100%, 360px); }
</style>
