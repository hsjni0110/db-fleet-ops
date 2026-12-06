<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { getDatabaseInstance } from '../api/databaseApi';
import { getApiErrorMessage } from '../api/http';
import { captureObservation, loadObservation, searchObservations, loadPlans, matchRequestExecutions, loadSavedIndexes, explainExecution, inspectIndexes, loadRequestTraces } from '../api/investigationApi';
import type { DiagnosticRow, Observation, Evidence, RequestTrace } from '../types/investigation';
import { diagnosticNumber as number, diagnosticDuration as duration, diagnosticTime as time } from '../utils/diagnosticFormat';
import DiagnosticEvidence from '../components/DiagnosticEvidence.vue';

const route = useRoute(), router = useRouter();
const db = Number(route.params.databaseId);
const initialBaselineId=Number(route.query.baselineObservation);
const initialBaselineExecution=String(route.query.baselineExecution ?? '');
const dbName = ref(`DB ${db}`);
const mode = ref(String(route.query.mode ?? 'live'));
const filter = ref(String(route.query.q ?? ''));
const requestFilter = ref(String(route.query.request ?? ''));
const localDate = (d: Date) => new Date(d.getTime() - d.getTimezoneOffset()*60000).toISOString().slice(0,19);
const from = ref(String(route.query.from ?? localDate(new Date(Date.now()-3600000))));
const to = ref(String(route.query.to ?? localDate(new Date())));
const observations = ref<Observation[]>([]);
const observation = ref<Observation>();
const executionKey = ref(String(route.query.execution ?? ''));
const panel = ref(String(route.query.panel ?? 'execution'));
const busy = ref(false), error = ref('');
const plans = ref<Evidence[]>([]), indexEvidence = ref<Evidence>();
const traces = ref<RequestTrace[]>([]), tracesLoaded = ref(false);
const traceTarget = ref('');
const blockerThread = ref<number>();
const chain = ref<number[]>([]);
const refreshEvidence = ref<Observation>();
const baseline = ref<{ row: DiagnosticRow; observationId: number; at: string; db: number; serverUuid: string; bootAt: string }>();
const compareRows = ref<DiagnosticRow[]>([]);
const requestMatches = ref<Set<string> | null>(null);
let selectionVersion = 0;
const key = (r: DiagnosticRow) => `${r.threadId}:${r.eventId}`;
const rows = (name: string) => observation.value?.evidence[name]?.rows ?? [];
const running = (r: DiagnosticRow) => r.endEventId == null;
const executions = computed(() => {
  const all = new Map<string, DiagnosticRow>();
  for (const source of ['current', 'history', 'history_long']) for(const r of rows(source)) {
    if (!all.has(key(r))) all.set(key(r), { ...r, source });
  }
  return [...all.values()].sort((a,b) => Number(b.seconds ?? 0)-Number(a.seconds ?? 0));
});
const candidates = computed(() => executions.value.filter(r => String(r.sqlText ?? '').toLowerCase().includes(filter.value.toLowerCase()) && (!requestMatches.value || requestMatches.value.has(key(r)))));
const page = ref(1);
const pageSize = 15;
const pageCount = computed(() => Math.max(1, Math.ceil(candidates.value.length / pageSize)));
const pageRows = computed(() => candidates.value.slice((page.value - 1) * pageSize, page.value * pageSize));
watch([filter, requestMatches, observation], () => { page.value = 1; });
function backToList() { selectionVersion++; executionKey.value = ''; panel.value = 'execution'; sync(); }
function executionStatus(r: DiagnosticRow) { return running(r) ? '실행 중' : r.mysqlError ? '실패' : '완료'; }
const selected = computed(() => executions.value.find(r => key(r) === executionKey.value));
const selectedLocks = computed(() => rows('locks').filter(r => String(r.waitingThreadId) === String(selected.value?.threadId) && Number(r.waitingEventId) >= Number(selected.value?.eventId) && (selected.value?.endEventId == null || Number(r.waitingEventId) <= Number(selected.value.endEventId))));
const locks = computed(() => blockerThread.value == null ? selectedLocks.value : rows('locks').filter(r => Number(r.waitingThreadId) === blockerThread.value));
const digest = computed(() => rows('digests').find(r => r.digest === selected.value?.digest));
const latestPlan = computed(() => plans.value.at(-1));
const lockStatus = computed(() => {
  const e = observation.value?.evidence.locks;
  if (!e) return '당시 수집하지 않음';
  if (e.status === 'EMPTY') return '스냅샷의 Lock Wait 없음';
  return status(e);
});
function sourceLabel(name: string) { return ({connection:'DB 연결',consumers:'수집 설정',instruments:'측정 설정',current:'현재 실행',history:'최근 실행',history_long:'저장 이력',clock:'시각 기준'} as Record<string,string>)[name] ?? name; }
function status(e?: Evidence) { return ({ OK:'조회 완료', EMPTY:'조회 결과 없음', PARTIAL:'일부 수집. 설정 확인 필요', DISABLED:'수집 비활성', PERMISSION_DENIED:'조회 권한 부족', ENDED:'실행 종료', UNAVAILABLE:'추가 정보 필요', UNSUPPORTED:'지원하지 않는 조회', ERROR:'조회 실패' } as Record<string,string>)[e?.status ?? ''] ?? '당시 수집하지 않음'; }
function sync() {
  void router.replace({ query: { mode:mode.value, from:from.value, to:to.value, q:filter.value || undefined, request:requestFilter.value || undefined, observation:observation.value?.id, execution:executionKey.value || undefined, panel:panel.value, baselineObservation:baseline.value?.observationId, baselineExecution:baseline.value ? key(baseline.value.row) : undefined } });
}
async function task(action: () => Promise<void>) {
  busy.value=true; error.value='';
  try { await action(); } catch(e) { error.value=`${getApiErrorMessage(e)} 재조회 또는 DB 접속 권한 확인 필요`; }
  finally { busy.value=false; }
}
function setObservation(value: Observation) {
  selectionVersion++; observation.value=value; executionKey.value=''; plans.value=[]; indexEvidence.value=undefined;
  traces.value=[]; tracesLoaded.value=false; blockerThread.value=undefined; chain.value=[]; refreshEvidence.value=undefined; requestMatches.value=null; panel.value='execution'; sync();
}
async function search() { await task(async () => {
  if (mode.value==='live') { const result=await captureObservation(db); observations.value=[result]; setObservation(result); }
  else { observations.value=await searchObservations(db,new Date(from.value).toISOString(),new Date(to.value).toISOString()); observation.value=undefined; executionKey.value=''; if(observations.value[0]) setObservation(observations.value[0]); }
  await filterRequests(); sync();
}); }
async function filterRequests() {
  requestMatches.value=null;
  if (!requestFilter.value.trim() || !observation.value) return;
  const version=selectionVersion;
  const matches=await matchRequestExecutions(db,observation.value.id,requestFilter.value.trim());
  if(version===selectionVersion) requestMatches.value=new Set(matches);
}
async function changeObservation(id: number) { await task(async () => { const value=observations.value.find(o=>o.id===id); if(value) { setObservation(value); await filterRequests(); } }); }
async function choose(r: DiagnosticRow) {
  executionKey.value=key(r); panel.value='execution'; blockerThread.value=undefined; chain.value=[];
  plans.value=[]; indexEvidence.value=undefined; traces.value=[]; tracesLoaded.value=false;
  const version=++selectionVersion; sync();
  await task(async () => { const result=await loadPlans(db,observation.value!.id,key(r)); const saved=await loadSavedIndexes(db,observation.value!.id,key(r)); if(version===selectionVersion) { plans.value=result; indexEvidence.value=saved.at(-1); } });
}
function openPanel(value: string) { panel.value=value; sync(); }
async function plan(estimate: boolean) { await task(async () => {
  const version=selectionVersion;
  const result=await explainExecution(db,observation.value!.id,executionKey.value,estimate);
  if(version!==selectionVersion) return;
  plans.value.push(result); openPanel('plan');
}); }
async function indexes(schema: string, table: string) { await task(async () => {
  const version=selectionVersion;
  const result=await inspectIndexes(db,observation.value!.id,executionKey.value,schema,table); if(version!==selectionVersion) return; indexEvidence.value=result; openPanel('indexes');
}); }
async function logs(thread: number, session: number, label: string, selectedExecution?: string, transaction?: string) { await task(async () => {
  const version=selectionVersion;
  const result=await loadRequestTraces(db,observation.value!.id,thread,session,selectedExecution,transaction); if(version!==selectionVersion) return; traces.value=result; tracesLoaded.value=true; traceTarget.value=label; openPanel('logs');
}); }
function nextBlocker(r: DiagnosticRow) { chain.value.push(Number(r.waitingSessionId)); blockerThread.value=Number(r.blockingThreadId); }
function historyFor(thread: number) { return executions.value.filter(r => Number(r.threadId)===Number(thread)).sort((a,b) => Number(a.timerStart)-Number(b.timerStart)); }
function startTime(r: DiagnosticRow) {
  const clock=rows('clock')[0];
  if(!clock?.timerNow || r.timerStart==null) return undefined;
  return new Date(new Date(clock.wallTime).getTime()+(Number(r.timerStart)-Number(clock.timerNow))/1e9).toISOString();
}
function released(r: DiagnosticRow) {
  const current=refreshEvidence.value?.evidence.locks;
  return current && ['OK','EMPTY'].includes(current.status) && !current.rows.some(l => String(l.waitingTransactionId)===String(r.waitingTransactionId) && String(l.blockingTransactionId)===String(r.blockingTransactionId));
}
async function refreshLock() { await task(async () => { refreshEvidence.value=await captureObservation(db); }); }
function selectBaseline() {
  if(!selected.value || !observation.value) return;
  baseline.value={row:{...selected.value},observationId:observation.value.id,at:observation.value.observedAt,db,serverUuid:rows('identity')[0]?.serverUuid,bootAt:rows('identity')[0]?.bootAt}; sync();
}
async function compare() { await task(async () => {
  if(!selected.value || !baseline.value) return;
  const history=await searchObservations(db,new Date(from.value).toISOString(),new Date(to.value).toISOString());
  const found=new Map<string,DiagnosticRow>();
  for(const o of history.filter(o => { const identity=o.evidence.identity?.rows[0]; return identity?.serverUuid===baseline.value!.serverUuid && Math.abs(new Date(identity.bootAt).getTime()-new Date(baseline.value!.bootAt).getTime())<=2000; })) for(const source of ['current','history','history_long']) for(const r of o.evidence[source]?.rows ?? []) {
    if(r.endEventId!=null && key(r)!==key(baseline.value.row) && Number(r.timerStart)>Number(baseline.value.row.timerEnd) && r.sqlText===baseline.value.row.sqlText && r.schemaName===baseline.value.row.schemaName && o.observedAt>baseline.value.at) found.set(key(r),{...r,at:o.observedAt});
  }
  compareRows.value=[...found.values()]; openPanel('compare');
}); }
onMounted(async () => {
  await task(async () => {
    const details=await getDatabaseInstance(db); dbName.value=details.name;
    if(initialBaselineId && initialBaselineExecution) {
      const o=await loadObservation(db,initialBaselineId);
      const r=['current','history','history_long'].flatMap(n=>o.evidence[n]?.rows ?? []).find(r=>key(r)===initialBaselineExecution);
      if(r) baseline.value={row:r,observationId:o.id,at:o.observedAt,db,serverUuid:o.evidence.identity?.rows[0]?.serverUuid,bootAt:o.evidence.identity?.rows[0]?.bootAt};
    }
    if(route.query.observation) {
      const savedKey=executionKey.value, savedPanel=panel.value;
      setObservation(await loadObservation(db,Number(route.query.observation)));
      if(mode.value==='past') observations.value=await searchObservations(db,new Date(from.value).toISOString(),new Date(to.value).toISOString());
      if(savedKey) { const r=executions.value.find(r => key(r)===savedKey); if(r) await choose(r); }
      panel.value=savedPanel==='logs' || savedPanel==='compare' ? 'execution' : savedPanel; await filterRequests(); sync();
    } else {
      await search();
    }
  });
});
</script>

<template>
  <div class="investigation" :aria-busy="busy">
    <header class="page-context">
      <router-link :to="`/databases/${db}`">{{ dbName }}</router-link>
      <span v-if="observation">스냅샷 {{ time(observation.observedAt) }} KST</span>
    </header>
    <el-alert v-if="error" title="조회 실패. 오류 상세 확인 필요" type="error" :closable="false" show-icon />
    <details v-if="error"><summary>오류 상세</summary><pre>{{ error }}</pre></details>

    <template v-if="!selected">
      <section class="surface search-card" aria-label="조회 조건">
        <div class="search-row">
          <label>조회 시점<select v-model="mode" :disabled="busy" @change="sync"><option value="live">실시간</option><option value="past">이력</option></select></label>
          <label class="sql-filter">SQL<input v-model="filter" placeholder="UPDATE coupon" @input="sync" @keydown.enter="search" /></label>
          <el-button type="primary" :loading="busy" @click="search">조회</el-button>
        </div>
        <div v-if="mode==='past'" class="date-range"><label>시작 (KST)<input v-model="from" type="datetime-local" step="1" /></label><label>종료 (KST)<input v-model="to" type="datetime-local" step="1" /></label></div>
        <details class="search-extra" :open="!!requestFilter"><summary>Request ID 필터</summary><label>Request ID / Trace ID<input v-model="requestFilter" placeholder="coupon-request-1843" @keydown.enter="search" /></label></details>
      </section>
      <section class="surface">
        <div class="section-heading"><div><h2>SQL 실행 목록</h2><p class="muted">개별 실행 기준 / Duration 내림차순 / 시각 KST</p></div><span>{{ number(candidates.length) }}건</span></div>
        <label v-if="observations.length>1" class="record-picker">스냅샷<select :disabled="busy" :value="observation?.id" @change="changeObservation(Number(($event.target as HTMLSelectElement).value))"><option v-for="o in observations" :key="o.id" :value="o.id">{{ time(o.observedAt) }}</option></select></label>
        <p v-if="busy" role="status" class="muted">스냅샷 조회 중</p>
        <div v-else-if="!observation || !candidates.length" class="empty-state"><h3>{{ observation ? '검색 결과 없음' : '스냅샷 없음' }}</h3><p>조회 조건 변경 필요</p></div>
        <div v-else class="table-scroll" tabindex="0" aria-label="SQL 실행 목록">
          <table class="execution-table"><thead><tr><th scope="col">SQL</th><th scope="col" class="numeric" aria-sort="descending">Duration ↓</th><th scope="col" class="numeric">Rows Examined</th><th scope="col">Status</th><th scope="col" class="numeric">Session ID</th></tr></thead><tbody>
            <tr v-for="r in pageRows" :key="key(r)"><td><button class="sql-link" :disabled="busy" @click="choose(r)">{{ r.sqlText || 'SQL 미수집' }}</button></td><td class="numeric">{{ duration(r.seconds) }}</td><td class="numeric">{{ number(r.rowsExamined) }}</td><td><span class="status-label" :class="{warning:running(r),failed:!!r.mysqlError}">{{ executionStatus(r) }}</span></td><td class="numeric">{{ r.sessionId ?? '미수집' }}</td></tr>
          </tbody></table>
        </div>
        <div v-if="candidates.length>pageSize" class="pagination"><span>{{ page }} / {{ pageCount }} 페이지</span><el-button :disabled="page===1 || busy" @click="page--">이전</el-button><el-button :disabled="page>=pageCount || busy" @click="page++">다음</el-button></div>
        <details v-if="observation" class="evidence-group"><summary>수집 상태 및 진단 SQL</summary><DiagnosticEvidence v-for="name in ['connection','consumers','instruments','current','history','history_long','clock']" :key="name" :evidence="observation.evidence[name]" :title="sourceLabel(name)" /></details>
      </section>
    </template>

    <section v-else-if="observation" class="surface execution-detail">
      <div class="section-heading"><el-button :disabled="busy" @click="backToList">← SQL 목록</el-button><span class="muted">개별 실행 / Session {{ selected.sessionId ?? '미수집' }}</span></div>
      <pre class="selected-sql">{{ selected.sqlText || 'SQL 미수집' }}</pre>
      <div class="table-scroll" tabindex="0" aria-label="선택한 SQL 실행 통계"><table><thead><tr><th scope="col">Status</th><th scope="col" class="numeric">{{ running(selected) ? 'Elapsed Time' : 'Execution Time' }}</th><th scope="col" class="numeric">Rows Examined</th><th scope="col" class="numeric">Rows Affected</th><th scope="col">실행 시작 (추정)</th></tr></thead><tbody><tr><td><span class="status-label" :class="{warning:running(selected),failed:!!selected.mysqlError}">{{ executionStatus(selected) }}</span></td><td class="numeric">{{ duration(selected.seconds) }}</td><td class="numeric">{{ number(selected.rowsExamined) }}</td><td class="numeric">{{ number(selected.rowsAffected) }}</td><td class="timestamp">{{ time(startTime(selected)) }}</td></tr></tbody></table></div>
      <p v-if="running(selected)" class="muted">스냅샷 시점의 실행 상태 및 경과 시간</p>
      <nav class="diagnosis-nav" aria-label="SQL 분석 항목">
        <button :aria-current="panel==='execution' ? 'page' : undefined" @click="openPanel('execution')">분석 요약</button>
        <button :aria-current="panel==='locks' ? 'page' : undefined" @click="openPanel('locks')">Lock Wait<span v-if="selectedLocks.length" class="count">{{ selectedLocks.length }}</span></button>
        <button :disabled="busy" :aria-current="panel==='plan' || panel==='indexes' ? 'page' : undefined" @click="openPanel('plan')">실행계획</button>
        <button :disabled="busy || selected.sessionId==null" :aria-current="panel==='logs' ? 'page' : undefined" @click="logs(selected.threadId,selected.sessionId,'선택한 SQL',executionKey)">Trace</button>
      </nav>

      <div v-if="panel==='execution'" class="panel-body">
        <div class="section-heading"><h2>분석 요약</h2></div>
        <div class="table-scroll"><table><thead><tr><th scope="col">항목</th><th scope="col">관측 결과</th><th scope="col">상세</th></tr></thead><tbody>
          <tr><th scope="row">Lock Wait</th><td>{{ selectedLocks.length ? `${selectedLocks.length}건 감지` : ['OK','EMPTY'].includes(observation.evidence.locks?.status ?? '') ? '스냅샷 내 대기 없음' : lockStatus }}</td><td><button class="text-link" @click="openPanel('locks')">{{ selectedLocks.length ? 'Blocking Session 분석' : 'Lock Wait 상세' }}</button></td></tr>
          <tr><th scope="row">실행계획</th><td>{{ latestPlan ? status(latestPlan) : '저장된 실행계획 없음' }}</td><td><button class="text-link" @click="openPanel('plan')">실행계획 분석</button></td></tr>
        </tbody></table></div>
        <DiagnosticEvidence :evidence="observation.evidence[selected.source]" />
        <details><summary>Query Digest 누적 통계</summary><p class="muted">동일 SQL 패턴의 누적값 / 선택한 개별 실행과 별도 집계</p><div v-if="digest" class="table-scroll"><table><thead><tr><th class="numeric">Executions</th><th class="numeric">Rows Examined 합계</th><th class="numeric">평균 Execution Time</th></tr></thead><tbody><tr><td class="numeric">{{ number(digest.executionCount) }}</td><td class="numeric">{{ number(digest.totalRowsExamined) }}</td><td class="numeric">{{ duration(digest.averageSeconds) }}</td></tr></tbody></table></div><p v-else class="muted">수집된 통계 없음</p><DiagnosticEvidence :evidence="observation.evidence.digests" /></details>
        <details><summary>개선 전후 비교</summary><div class="date-range"><label>시작<input v-model="from" type="datetime-local" /></label><label>종료<input v-model="to" type="datetime-local" /></label></div><div class="action-row"><el-button @click="selectBaseline">비교 기준 저장</el-button><el-button v-if="baseline" :disabled="busy" @click="compare">결과 비교</el-button></div><p v-if="baseline" class="muted">기준 스냅샷 {{ time(baseline.at) }} KST</p></details>
      </div>
      <div v-else-if="panel==='locks'" class="panel-body">
        <div class="section-heading"><h2>Lock Wait</h2><el-button :disabled="busy" @click="refreshLock">현재 상태 확인</el-button></div>
        <p v-if="chain.length" class="muted">Blocking Chain {{ chain.join(' → ') }} → {{ locks[0]?.waitingSessionId ?? '추가 기록 없음' }}</p>
        <p v-if="!locks.length" class="empty-state">{{ ['OK','EMPTY'].includes(observation.evidence.locks?.status ?? '') ? '선택한 SQL의 스냅샷 내 Lock Wait 없음' : lockStatus }}</p>
        <article v-for="(lock,i) in locks" :key="i" class="lock-record">
          <div class="table-scroll"><table><thead><tr><th scope="col">항목</th><th scope="col">Waiting Session</th><th scope="col">Blocking Session</th></tr></thead><tbody>
            <tr><th scope="row">Session ID</th><td>{{ lock.waitingSessionId ?? '미수집' }}</td><td>{{ lock.blockingSessionId ?? '미수집' }}</td></tr>
            <tr><th scope="row">Transaction ID</th><td>{{ lock.waitingTransactionId ?? '미수집' }}</td><td>{{ lock.blockingTransactionId ?? '미수집' }}</td></tr>
            <tr><th scope="row">Lock Wait 시작</th><td class="timestamp">{{ time(lock.waitStartedAt) }}</td><td>해당 없음</td></tr>
            <tr><th scope="row">Transaction 시작</th><td>미수집</td><td class="timestamp">{{ time(lock.transactionStartedAt) }}</td></tr>
            <tr><th scope="row">Lock Mode</th><td>{{ lock.waitingLockMode ?? '미수집' }}</td><td>{{ lock.blockingLockMode ?? '미수집' }}</td></tr>
          </tbody></table></div>
          <p v-if="released(lock)" class="finding-line">Blocking Session {{ lock.blockingSessionId }}의 Lock Wait 해제 확인 / 스냅샷 보존</p>
          <div class="table-scroll target-table"><table><thead><tr><th scope="col">Table</th><th scope="col">Index</th><th scope="col">Lock Data</th></tr></thead><tbody><tr><td>{{ lock.schemaName }}.{{ lock.tableName }}</td><td><button class="text-link" :disabled="busy || !lock.schemaName || !lock.tableName" @click="indexes(lock.schemaName,lock.tableName)">{{ lock.indexName ?? '인덱스 구성' }}</button></td><td>{{ lock.lockData ?? '미수집' }}</td></tr></tbody></table></div>
          <div class="action-row"><el-button type="primary" :disabled="busy || lock.blockingSessionId==null" @click="logs(lock.blockingThreadId,lock.blockingSessionId,'Blocking Session',undefined,String(lock.blockingTransactionId))">Blocking Session Trace</el-button><el-button v-if="rows('locks').some(r=>Number(r.waitingThreadId)===Number(lock.blockingThreadId))" :disabled="chain.includes(Number(lock.blockingSessionId))" @click="nextBlocker(lock)">다음 Blocking Session</el-button></div>
          <details><summary>Blocking Session SQL 이력</summary><p class="muted">{{ lock.blockingSql ? '스냅샷 시점의 실행 SQL' : 'Idle Transaction / Lock 보유' }}</p><pre v-if="lock.blockingSql">{{ lock.blockingSql }}</pre><div v-if="historyFor(lock.blockingThreadId).length" class="table-scroll"><table><thead><tr><th>실행 시작 (추정)</th><th>SQL</th><th class="numeric">Duration</th><th>Status</th></tr></thead><tbody><tr v-for="r in historyFor(lock.blockingThreadId)" :key="key(r)"><td class="timestamp">{{ time(startTime(r)) }}</td><td><code>{{ r.sqlText }}</code></td><td class="numeric">{{ duration(r.seconds) }}</td><td>{{ executionStatus(r) }}</td></tr></tbody></table></div><p v-else class="muted">수집된 SQL 이력 없음</p></details>
        </article>
        <p v-if="refreshEvidence" class="muted">재확인 {{ time(refreshEvidence.observedAt) }} KST / {{ status(refreshEvidence.evidence.locks) }}</p>
        <details class="evidence-group"><summary>진단 SQL 및 원본 결과</summary><DiagnosticEvidence :evidence="observation.evidence.locks" title="Lock Wait" /><DiagnosticEvidence :evidence="observation.evidence.transactions" title="Transaction" /><DiagnosticEvidence :evidence="observation.evidence.history" title="SQL 이력" /><DiagnosticEvidence :evidence="refreshEvidence?.evidence.locks" title="현재 상태" /></details>
      </div>
      <div v-else-if="panel==='plan'" class="panel-body">
        <div class="section-heading"><h2>실행계획</h2><div class="action-row"><el-button v-if="running(selected)" :disabled="busy" @click="plan(false)">EXPLAIN FOR CONNECTION</el-button><el-button :disabled="busy" @click="plan(true)">EXPLAIN</el-button></div></div>
        <p v-if="!plans.length" class="empty-state">저장된 실행계획 없음 / EXPLAIN 조회 가능</p>
        <template v-if="latestPlan"><p class="muted">{{ latestPlan.question.includes('예상') ? '현재 조건으로 조회한 예상 실행계획' : '런타임 실행계획' }} / {{ time(latestPlan.observedAt) }} KST</p><p v-if="latestPlan.status!=='OK'">{{ status(latestPlan) }}</p><div class="table-scroll"><table v-if="latestPlan.status==='OK' && latestPlan.rows.length"><thead><tr><th>Table</th><th>Access Type</th><th>Index</th><th class="numeric">Estimated Rows</th></tr></thead><tbody><tr v-for="(r,j) in latestPlan.rows" :key="j"><td>{{ r.table ?? '미수집' }}</td><td>{{ r.type ?? '미수집' }}</td><td><button v-if="r.table" class="text-link" :disabled="busy || !selected.schemaName" @click="indexes(selected.schemaName,r.table)">{{ r.key ?? '인덱스 없음' }} →</button><span v-else>미수집</span></td><td class="numeric">{{ number(r.rows) }}</td></tr></tbody></table></div><DiagnosticEvidence :evidence="latestPlan" /></template>
        <details v-if="plans.length>1"><summary>이전 실행계획</summary><DiagnosticEvidence v-for="(p,i) in plans.slice(0,-1)" :key="i" :evidence="p" :title="time(p.observedAt)" /></details>
      </div>
      <div v-else-if="panel==='indexes'" class="panel-body"><div class="section-heading"><h2>인덱스 구성</h2><el-button @click="openPanel(latestPlan ? 'plan':'locks')">돌아가기</el-button></div><p class="muted">조회 {{ time(indexEvidence?.observedAt) }} KST</p><p v-if="indexEvidence?.status!=='OK'">{{ status(indexEvidence) }}</p><div class="table-scroll"><table v-if="indexEvidence?.rows.length"><thead><tr><th>Index</th><th class="numeric">Sequence</th><th>Column</th></tr></thead><tbody><tr v-for="(r,i) in indexEvidence.rows" :key="i"><td>{{ r.indexName }}</td><td class="numeric">{{ r.columnOrder }}</td><td>{{ r.columnName }}</td></tr></tbody></table></div><DiagnosticEvidence :evidence="indexEvidence" /></div>
      <div v-else-if="panel==='logs'" class="panel-body"><div class="section-heading"><h2>Trace</h2><span class="muted">{{ traceTarget }}</span></div><p v-if="tracesLoaded && !traces.length" class="empty-state">연계 Trace 없음 / 애플리케이션 Trace 수집 필요</p><article v-for="(trace,i) in traces" :key="i" class="trace-record"><h3>Request ID {{ trace.requestId }}</h3><div class="table-scroll"><table><thead><tr><th>Span</th><th>시작</th><th>종료</th><th class="numeric">Duration</th></tr></thead><tbody><tr v-for="(span,j) in trace.spans" :key="j"><td>{{ span.name }}</td><td class="timestamp">{{ time(span.startedAt) }}</td><td class="timestamp">{{ time(span.endedAt) }}</td><td class="numeric">{{ duration((new Date(span.endedAt).getTime()-new Date(span.startedAt).getTime())/1000) }}</td></tr></tbody></table></div><details><summary>원본 Trace</summary><pre>{{ JSON.stringify(trace,null,2) }}</pre></details></article></div>
      <div v-else-if="panel==='compare' && baseline" class="panel-body"><h2>개선 전후 비교</h2><p class="muted">동일 SQL의 완료 실행 기준 / 서버 재시작 이후 비교 제외</p><div class="table-scroll"><table><thead><tr><th>스냅샷</th><th class="numeric">Execution Time</th><th class="numeric">Rows Examined</th></tr></thead><tbody><tr><td>비교 기준 {{ time(baseline.at) }}</td><td class="numeric">{{ duration(baseline.row.seconds) }}</td><td class="numeric">{{ number(baseline.row.rowsExamined) }}</td></tr><tr v-for="(r,i) in compareRows" :key="i"><td>{{ time(r.at) }}</td><td class="numeric">{{ duration(r.seconds) }}</td><td class="numeric">{{ number(r.rowsExamined) }}</td></tr></tbody></table></div><p v-if="!compareRows.length" class="empty-state">비교 가능한 실행 없음 / 기간 변경 또는 추가 수집 필요</p></div>
    </section>
  </div>
</template>

<style scoped>
.investigation { display:grid; gap:20px; min-width:0; font-size:13px; }
.page-context,.section-heading { display:flex; align-items:center; justify-content:space-between; gap:16px; flex-wrap:wrap; }
.page-context { font-size:13px; } .page-context>span,.muted { color:var(--muted); font-size:12px; }
.surface { background:var(--surface); border:1px solid var(--line); border-radius:var(--radius); padding:24px; min-width:0; }
h2 { font-size:16px; margin:0; } h3 { font-size:14px; margin-block:20px 12px; } p { line-height:1.6; }
.section-heading { margin-bottom:20px; } .section-heading p { margin:6px 0 0; }
.search-row { display:flex; gap:16px; align-items:end; } .sql-filter { flex:1; } .search-row>label:first-child { flex-basis:160px; }
label { display:grid; gap:6px; font-size:12px; font-weight:600; min-width:0; }
input,select { width:100%; min-width:0; background:var(--surface); color:var(--text); border:1px solid var(--line); border-radius:4px; padding:8px 10px; min-height:36px; font:inherit; }
.date-range { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:16px; margin-block:16px; }
.search-extra { margin-bottom:0; padding-top:16px; border-top:1px solid var(--line); } .search-extra label { max-width:480px; margin-top:16px; }
.record-picker { max-width:360px; margin-bottom:20px; }
.table-scroll { overflow:auto; min-width:0; } table { width:100%; border-collapse:collapse; font-size:13px; font-variant-numeric:tabular-nums; }
th,td { padding:14px 16px; border-bottom:1px solid var(--line); text-align:start; vertical-align:top; } thead th { background:var(--canvas); color:var(--muted); font-size:12px; font-weight:600; white-space:nowrap; } tbody th { font-weight:500; color:var(--muted); width:180px; }
.numeric { text-align:end; white-space:nowrap; } .timestamp { white-space:nowrap; font-variant-numeric:tabular-nums; }
.execution-table { min-width:740px; } .execution-table td { vertical-align:middle; } .execution-table th:first-child { width:50%; } .execution-table tbody tr:hover { background:var(--canvas); }
.sql-link { width:100%; min-width:180px; text-align:start; border:0; background:none; color:var(--accent); cursor:pointer; font:12px/1.6 ui-monospace,SFMono-Regular,monospace; padding:2px 0; display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; overflow-wrap:anywhere; }
.sql-link:hover { text-decoration:underline; } .status-label { display:inline-block; padding:3px 8px; border-radius:4px; background:var(--canvas); font-size:12px; white-space:nowrap; } .status-label.warning { background:#fff5db; color:#805500; } .status-label.failed { background:#fff0f0; color:#a62929; }
.pagination { display:flex; align-items:center; justify-content:flex-end; gap:12px; margin-top:20px; color:var(--muted); font-size:12px; }
pre { white-space:pre-wrap; overflow-wrap:anywhere; font:12px/1.7 ui-monospace,SFMono-Regular,monospace; padding:16px; background:var(--canvas); max-height:320px; overflow:auto; } code { font-size:12px; overflow-wrap:anywhere; } .selected-sql { margin:0 0 20px; }
.diagnosis-nav { display:flex; gap:24px; border-bottom:1px solid var(--line); margin-top:24px; overflow:auto; }
.diagnosis-nav button { color:var(--muted); background:none; border:0; border-bottom:2px solid transparent; padding:12px 2px; cursor:pointer; white-space:nowrap; font:inherit; }
.diagnosis-nav [aria-current] { border-bottom-color:var(--accent); color:var(--accent); font-weight:600; } .count { margin-inline-start:8px; }
.panel-body { padding-top:24px; } .target-table { margin-top:20px; } .finding-line { padding:12px 16px; background:var(--canvas); font-weight:500; }
.action-row { display:flex; flex-wrap:wrap; gap:12px; margin-block:20px; } .section-heading .action-row { margin:0; }
.el-button { margin:0; white-space:normal; height:auto; min-height:36px; line-height:1.4; padding:8px 12px; max-width:100%; }
.text-link { border:0; background:none; text-decoration:underline; cursor:pointer; text-align:start; color:var(--accent); padding:0; font:inherit; }
details { margin-top:20px; } summary { cursor:pointer; font-size:13px; font-weight:500; padding-block:4px; } .evidence-group { padding-top:16px; border-top:1px solid var(--line); }
.lock-record + .lock-record,.trace-record + .trace-record { margin-top:28px; border-top:1px solid var(--line); padding-top:28px; }
.empty-state { padding:40px 16px; text-align:center; color:var(--muted); } button:disabled { cursor:not-allowed; opacity:.6; } :focus-visible { outline:2px solid var(--accent); outline-offset:3px; }
@media(max-width:600px) { .surface { padding:16px; } .search-row { flex-wrap:wrap; } .search-row>label:first-child { flex-basis:100%; } .search-row .sql-filter { min-width:130px; } .date-range { grid-template-columns:minmax(0,1fr); } .diagnosis-nav { gap:20px; } th,td { padding:12px; } .page-context>span { overflow-wrap:anywhere; } }
</style>
