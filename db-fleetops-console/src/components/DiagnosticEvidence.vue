<script setup lang="ts">
import type { Evidence } from '../types/investigation';
defineProps<{ evidence?: Evidence }>();
const statuses: Record<string, string> = { OK: '조회 완료', EMPTY: '조회 결과 없음', PARTIAL:'일부 수집 · 설정 확인 필요', DISABLED: '수집 비활성', PERMISSION_DENIED: '조회 권한 부족', ENDED: '실행 종료', UNSUPPORTED: '지원하지 않는 조회', UNAVAILABLE: '추가 정보 필요', ERROR: '조회 실패' };
</script>
<template>
  <details v-if="evidence" class="diagnostic-evidence">
    <summary>실행한 진단 SQL 보기 · {{ evidence.question }}</summary>
    <p>{{ statuses[evidence.status] ?? evidence.status }} · 관측 {{ evidence.observedAt }} (UTC)</p>
    <p v-if="evidence.message">{{ evidence.message }}</p>
    <pre>{{ evidence.sql || '진단 SQL을 실행하지 않았습니다.' }}</pre>
    <p>자동 전달한 조건: <code>{{ JSON.stringify(evidence.parameters) }}</code></p>
    <details><summary>원본 결과 {{ evidence.rows.length }}행 펼치기</summary><pre>{{ JSON.stringify(evidence.rows, null, 2) }}</pre></details>
  </details>
</template>
<style scoped>
.diagnostic-evidence { margin-block: 16px; padding: 12px 16px; background: var(--canvas); border: 1px solid var(--line); border-radius: var(--radius); }
summary { cursor: pointer; font-weight: 600; overflow-wrap: anywhere; }
pre { white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; max-height: 360px; overflow: auto; }
p { font-size: 12px; color: var(--muted); overflow-wrap: anywhere; }
</style>
