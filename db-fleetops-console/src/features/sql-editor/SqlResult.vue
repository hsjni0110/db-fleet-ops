<script setup lang="ts">
import type { SqlExecution } from "./types";
defineProps<{ execution: SqlExecution }>();
</script>
<template>
  <section class="sql-result" aria-label="SQL 실행 결과">
    <div class="result-meta">
      <strong>{{
        execution.state === "SUCCEEDED"
          ? "실행 완료"
          : execution.state === "FAILED"
            ? "SQL 오류"
            : execution.state === "REQUIRES_INSPECTION"
              ? "결과 미확정"
              : "실행 중"
      }}</strong>
      <span v-if="execution.result.elapsedMillis !== undefined"
        >{{ execution.result.elapsedMillis }} ms</span
      >
      <span v-if="execution.result.affectedRows != null"
        >변경 {{ execution.result.affectedRows }}행</span
      >
      <span v-if="execution.result.rows"
        >조회 {{ execution.result.rows.length }}행</span
      >
    </div>
    <p v-if="execution.result.errorMessage" role="alert" class="error">
      <code>{{ execution.result.errorCode }}</code>
      {{ execution.result.errorMessage }}
    </p>
    <p v-if="execution.state === 'REQUIRES_INSPECTION'" role="alert">
      커밋 여부를 확인할 수 없습니다. 변경 SQL을 다시 실행하기 전에 DB 데이터를
      확인하세요.
    </p>
    <p
      v-if="
        execution.result.haCompatible === false &&
        execution.result.executionStarted !== false
      "
      class="error"
    >
      서비스 계정 권한이 HA 자동 복원 범위를 벗어났거나 확인되지 않았습니다.
      자동 전환 전 권한 확인이 필요합니다.
    </p>
    <p v-if="execution.result.truncated">
      결과 제한에 도달했습니다. LIMIT 또는 WHERE 조건을 추가하세요.
    </p>
    <div v-if="execution.result.columns?.length" class="result-scroll">
      <table>
        <thead>
          <tr>
            <th v-for="(column, i) in execution.result.columns" :key="i">
              {{ column.name }}<small>{{ column.type }}</small>
            </th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, i) in execution.result.rows" :key="i">
            <td v-for="(cell, j) in row" :key="j">
              <span v-if="cell === null" class="null">NULL</span
              ><template v-else>{{ cell }}</template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>
<style scoped>
.result-meta {
  display: flex;
  gap: 20px;
  align-items: center;
  margin-bottom: 12px;
  font-size: 13px;
}
.result-meta span,
small {
  color: var(--text-muted, #64748b);
}
.result-scroll {
  overflow: auto;
  max-height: 440px;
}
table {
  border-collapse: collapse;
  width: 100%;
  font:
    12px ui-monospace,
    monospace;
}
th,
td {
  padding: 9px 12px;
  text-align: left;
  border: 1px solid var(--border, #e2e8f0);
  white-space: pre;
  max-width: 600px;
  overflow: auto;
}
th {
  background: var(--surface-muted, #f8fafc);
  position: sticky;
  top: 0;
}
small {
  display: block;
  font-weight: 400;
  margin-top: 3px;
}
.null {
  color: #8b5cf6;
  font-style: italic;
}
.error {
  color: #b42318;
}
p {
  font-size: 13px;
}
</style>
