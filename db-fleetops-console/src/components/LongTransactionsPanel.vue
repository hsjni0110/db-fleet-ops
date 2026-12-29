<script setup lang="ts">
import { ref, watch, onUnmounted } from "vue";
import { Refresh } from "@element-plus/icons-vue";
import { getLongTransactions, getApiErrorMessage } from "../api";
import type { LongTransactionResponse } from "../types";
const props = defineProps<{ databaseId: number }>();
const longTransactions = ref<LongTransactionResponse[]>([]);
const loadingLongTransactions = ref(false);
const longTransactionsError = ref("");
let request = 0;
onUnmounted(() => {
  request++;
});
function formatSeconds(seconds: number) {
  return `${seconds.toLocaleString()}초`;
}
async function loadLongTransactions() {
  const version = ++request;
  loadingLongTransactions.value = true;
  longTransactionsError.value = "";
  longTransactions.value = [];
  try {
    const rows = await getLongTransactions(props.databaseId);
    if (version === request) longTransactions.value = rows;
  } catch (error) {
    if (version === request)
      longTransactionsError.value = getApiErrorMessage(error);
  } finally {
    if (version === request) loadingLongTransactions.value = false;
  }
}
watch(() => props.databaseId, loadLongTransactions, { immediate: true });
</script>
<template>
  <section>
    <div class="tab-toolbar">
      <h3>장기 실행 트랜잭션</h3>

      <el-button
        size="small"
        :icon="Refresh"
        :loading="loadingLongTransactions"
        @click="loadLongTransactions"
      >
        새로고침
      </el-button>
    </div>

    <el-alert
      v-if="longTransactionsError"
      type="error"
      show-icon
      :closable="false"
      class="page-alert"
    >
      <template #title>장기 실행 트랜잭션 조회 실패</template>
      <p>{{ longTransactionsError }}</p>
    </el-alert>

    <el-table
      scrollbar-tabindex="0"
      v-loading="loadingLongTransactions"
      :data="longTransactions"
      border
      stripe
      empty-text="장기 실행 트랜잭션 없음"
    >
      <el-table-column
        prop="transactionId"
        label="트랜잭션 번호"
        min-width="160"
      />
      <el-table-column prop="state" label="상태" width="140" />
      <el-table-column prop="startedAt" label="시작 시각" min-width="180" />
      <el-table-column prop="durationSeconds" label="실행 시간" width="140">
        <template #default="{ row }">
          {{ formatSeconds(row.durationSeconds) }}
        </template>
      </el-table-column>
      <el-table-column prop="threadId" label="스레드 번호" width="120" />
      <el-table-column
        prop="queryPreview"
        label="쿼리"
        min-width="320"
        show-overflow-tooltip
      />
    </el-table>
  </section>
</template>
