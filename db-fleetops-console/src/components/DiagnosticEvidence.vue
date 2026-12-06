<script setup lang="ts">
import { diagnosticTime } from '../utils/diagnosticFormat';
import type { Evidence } from '../types/investigation';
withDefaults(defineProps<{ evidence?: Evidence; title?: string }>(), { title: '진단 SQL 및 원본 결과' });
const statuses: Record<string, string> = { OK: '조회 완료', EMPTY: '조회 결과 없음', PARTIAL:'일부 수집', DISABLED: '수집 비활성', PERMISSION_DENIED: '조회 권한 부족', ENDED: '실행 종료', UNSUPPORTED: '조회 미지원', UNAVAILABLE: '추가 정보 필요', ERROR: '조회 실패' };
</script>
<template>
  <details v-if="evidence" class="diagnostic-evidence">
    <summary>{{ title }}</summary>
    <dl><div><dt>결과</dt><dd>{{ statuses[evidence.status] ?? evidence.status }}</dd></div><div><dt>조회 시각</dt><dd>{{ diagnosticTime(evidence.observedAt) }} KST</dd></div></dl>
    <pre>{{ evidence.sql || '진단 SQL 실행 전' }}</pre>
    <p v-if="evidence.parameters.length">조회 조건 <code>{{ JSON.stringify(evidence.parameters) }}</code></p>
    <details><summary>원본 결과 ({{ evidence.rows.length }}행)</summary><pre>{{ JSON.stringify({ message:evidence.message || undefined, rows:evidence.rows }, null, 2) }}</pre></details>
  </details>
</template>
<style scoped>
.diagnostic-evidence { margin-block:16px; padding:12px 0; border-top:1px solid var(--line); }
summary { cursor:pointer; font-size:13px; font-weight:600; overflow-wrap:anywhere; }
pre { white-space:pre-wrap; overflow-wrap:anywhere; font-size:12px; max-height:360px; overflow:auto; background:var(--canvas); padding:12px; }
p,dl { font-size:12px; color:var(--muted); overflow-wrap:anywhere; } dl>div { display:flex; flex-wrap:wrap; gap:12px; margin-block:8px; } dd { margin:0; }
:focus-visible { outline:2px solid var(--accent); outline-offset:3px; }
</style>
