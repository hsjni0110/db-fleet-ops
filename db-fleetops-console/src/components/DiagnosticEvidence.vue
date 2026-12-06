<script setup lang="ts">
import { computed } from 'vue';
import { diagnosticTime, diagnosticDuration, diagnosticNumber } from '../utils/diagnosticFormat';
import type { Evidence, DiagnosticRow } from '../types/investigation';
const props = withDefaults(defineProps<{ evidence?: Evidence; title?: string; selectedRows?: DiagnosticRow[]; selectionLabel?: string }>(), { title: '진단 SQL 및 원본 결과', selectionLabel: '선택한 대상' });
const statuses: Record<string, string> = { OK: '조회 완료', EMPTY: '조회 결과 없음', PARTIAL:'일부 수집', DISABLED: '수집 비활성', PERMISSION_DENIED: '조회 권한 부족', ENDED: '실행 종료', UNSUPPORTED: '조회 미지원', UNAVAILABLE: '추가 정보 필요', ERROR: '조회 실패' };
const fields: Record<string, string> = { sessionId:'Session ID',threadId:'Thread ID',eventId:'Event ID',sqlText:'SQL',seconds:'Duration',rowsExamined:'Rows Examined',rowsAffected:'Rows Affected',waitingSessionId:'Waiting Session',blockingSessionId:'Blocking Session',waitingTransactionId:'Waiting Transaction',blockingTransactionId:'Blocking Transaction',transactionId:'Transaction ID',state:'State',startedAt:'Transaction 시작',waitStartedAt:'Lock Wait 시작',schemaName:'Schema',tableName:'Table',indexName:'Index',waitingLockMode:'Requested Lock Mode',blockingLockMode:'Granted Lock Mode',executionCount:'Executions',totalRowsExamined:'Rows Examined 합계',averageSeconds:'평균 Duration' };
const columns = computed(() => Object.entries(fields).filter(([key]) => props.selectedRows?.some(row => key in row)));
function value(row: DiagnosticRow, key: string) {
  if (row[key] == null) return '미수집';
  if (key.endsWith('At')) return diagnosticTime(row[key]);
  if (key==='seconds' || key==='averageSeconds') return diagnosticDuration(row[key]);
  return typeof row[key]==='number' ? diagnosticNumber(row[key]) : String(row[key]);
}
</script>
<template>
  <details v-if="evidence" class="diagnostic-evidence">
    <summary>{{ title }}</summary>
    <dl><div><dt>결과</dt><dd>{{ statuses[evidence.status] ?? evidence.status }}</dd></div><div><dt>조회 시각</dt><dd>{{ diagnosticTime(evidence.observedAt) }} KST</dd></div></dl>
    <p v-if="evidence.message" class="evidence-message">{{ evidence.message }}</p>
    <template v-if="selectedRows !== undefined">
      <h3>{{ selectionLabel }} / {{ selectedRows.length }}건</h3>
      <p v-if="!selectedRows.length">선택한 대상의 수집 결과 없음</p>
      <div v-for="(row,index) in selectedRows" :key="index" class="selected-result" tabindex="0" :aria-label="`${selectionLabel} 결과 ${index+1}`">
        <table><caption v-if="selectedRows.length>1">결과 {{ index+1 }}</caption><tbody><tr v-for="[key,label] in columns" :key="key"><th scope="row">{{ label }}</th><td :class="{sql:key==='sqlText'}">{{ value(row,key) }}</td></tr></tbody></table>
      </div>
    </template>
    <h3>실행한 진단 SQL</h3>
    <pre tabindex="0" aria-label="실행한 진단 SQL">{{ evidence.sql || '진단 SQL 실행 전' }}</pre>
    <p v-if="evidence.parameters.length">조회 조건 <code>{{ JSON.stringify(evidence.parameters) }}</code></p>
    <details><summary>전체 원본 결과 ({{ evidence.rows.length }}행)</summary><p v-if="selectedRows !== undefined">전체 수집 범위 / 선택한 대상 외 결과 포함</p><pre tabindex="0" aria-label="전체 원본 JSON">{{ JSON.stringify({ message:evidence.message || undefined, rows:evidence.rows }, null, 2) }}</pre></details>
  </details>
</template>
<style scoped>
.diagnostic-evidence { margin-block:16px; padding:16px 0; border-top:1px solid var(--line); min-width:0; }
summary { cursor:pointer; font-size:13px; font-weight:600; overflow-wrap:anywhere; padding-block:6px; }
h3 { font-size:13px; margin:16px 0 10px; }
pre { white-space:pre-wrap; overflow-wrap:anywhere; font-size:12px; max-height:360px; overflow:auto; background:var(--canvas); padding:12px; border:1px solid #c9cdd2; }
p,dl { font-size:12px; color:var(--muted); overflow-wrap:anywhere; } dl>div { display:flex; flex-wrap:wrap; gap:12px; margin-block:8px; } dd { margin:0; }
.selected-result { overflow:auto; margin-bottom:12px; } table { border-collapse:collapse; width:100%; font-size:13px; } th,td { border:1px solid #c9cdd2; padding:10px 12px; text-align:start; vertical-align:top; overflow-wrap:anywhere; } th { background:#edf0f3; width:170px; font-weight:500; } td { font-variant-numeric:tabular-nums; } .sql { font-family:ui-monospace,monospace; } .evidence-message { padding:12px; background:#fff3d4; color:#705000; }
:focus-visible { outline:2px solid var(--accent); outline-offset:3px; }
@media(max-width:600px) { th { width:100px; } th,td { padding:8px; } }
</style>
