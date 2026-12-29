<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch, nextTick } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { getDatabaseInstance } from '../api/databaseApi';
import { getApiErrorMessage } from '../api/http';
import { captureObservation, loadObservation, searchObservations, loadPlans, matchRequestExecutions, loadSavedIndexes, explainExecution, inspectIndexes, loadRequestTraces } from '../api/investigationApi';
import type { DiagnosticRow, ExecutionRow, Observation, Evidence, RequestTrace } from '../types/investigation';
import { diagnosticNumber as number, diagnosticDuration as duration, diagnosticTime as time } from '../utils/diagnosticFormat';
import { aggregateExecutions, snapshotExecutions, executionStart, locksFor, isDiagnosticSql, scanFinding } from '../utils/investigationView';
import DiagnosticEvidence from '../components/DiagnosticEvidence.vue';

const KOREA_TIME_OFFSET_MS = 9 * 60 * 60 * 1000;
const DEFAULT_SEARCH_WINDOW_MS = 60 * 60 * 1000;
const MAX_SEARCH_RANGE_MS = 7 * 24 * 60 * 60 * 1000;
const REQUEST_MATCH_CONCURRENCY = 6;
const BOOT_ESTIMATE_TOLERANCE_MS = 2000;

const route = useRoute(), router = useRouter();
const db = Number(route.params.databaseId);
const initialBaselineId=Number(route.query.baselineObservation);
const initialBaselineExecution=String(route.query.baselineExecution ?? '');
const dbName = ref(`DB ${db}`);
const mode = ref(String(route.query.mode ?? 'live'));
const filter = ref(String(route.query.q ?? ''));
const requestFilter = ref(String(route.query.request ?? ''));
const localDate = (d: Date) => new Date(d.getTime() + KOREA_TIME_OFFSET_MS).toISOString().slice(0,19);
const rangeTime = (value: string) => new Date(`${value}+09:00`).getTime();
const from = ref(String(route.query.from ?? localDate(new Date(Date.now()-DEFAULT_SEARCH_WINDOW_MS))));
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
const baseline = ref<{ row: DiagnosticRow; observationId: number; at: string; db: number; serverUuid?: string | null; bootAt?: string | null }>();
const compareRows = ref<DiagnosticRow[]>([]);
const requestMatches = ref<Set<string> | null>(null);
const minimumDuration = ref(0);
const includeDiagnostics = ref(false);
const appliedQuery = ref<{ mode: string; from: string; to: string; request: string }>();
const queryDirty = computed(() => !appliedQuery.value || appliedQuery.value.mode!==mode.value || (mode.value==='past' && (appliedQuery.value.from!==from.value || appliedQuery.value.to!==to.value)) || appliedQuery.value.request!==requestFilter.value.trim());
const detailHeading = ref<HTMLElement>();
const listHeading = ref<HTMLElement>();
const lastSelection = ref('');
const traceSession = ref<number>();
const traceTransaction = ref<string>();
const traceIsBlocker = ref(false);
const indexReturnPanel = ref('plan');
async function focusHeading(detail: boolean) { await nextTick(); (detail ? detailHeading.value : listHeading.value)?.focus(); }

let selectionVersion = 0;
const key = (r: DiagnosticRow) => `${r.threadId}:${r.eventId}`;
const rows = (name: string) => observation.value?.evidence[name]?.rows ?? [];
const running = (r: DiagnosticRow) => r.endEventId == null;
const executions = computed(() => snapshotExecutions(observation.value));
const collectedExecutions = computed(() => aggregateExecutions(observations.value));
const rangeExecutions = computed(() => aggregateExecutions(observations.value,
  appliedQuery.value?.mode === 'past' ? rangeTime(appliedQuery.value.from) : undefined,
  appliedQuery.value?.mode === 'past' ? rangeTime(appliedQuery.value.to) : undefined));
const candidates = computed(() => rangeExecutions.value.filter(r =>
  String(r.sqlText ?? '').toLowerCase().includes(filter.value.toLowerCase())
  && Number(r.seconds ?? 0) >= minimumDuration.value
  && (includeDiagnostics.value || !isDiagnosticSql(r.sqlText))
  && (!requestMatches.value || r.samples?.some(sample => requestMatches.value!.has(sample.identity)))));
const page = ref(1);
const pageSize = 15;
const pageCount = computed(() => Math.max(1, Math.ceil(candidates.value.length / pageSize)));
const pageRows = computed(() => candidates.value.slice((page.value - 1) * pageSize, page.value * pageSize));
watch([filter, requestMatches, observations, minimumDuration, includeDiagnostics], () => { page.value = 1; });
function backToList() { selectionVersion++; executionKey.value = ''; panel.value = 'execution'; sync(); void focusHeading(false); }
function executionStatus(r: DiagnosticRow) { return running(r) ? '관측 당시 실행 중' : r.mysqlError ? '실패' : '완료'; }
const selected = computed(() => executions.value.find(r => key(r) === executionKey.value));
const selectedAggregate = computed(() => selected.value ? collectedExecutions.value.find(r => r.samples?.some(sample => sample.identity === selected.value!.identity)) : undefined);
const selectedSamples = computed<ExecutionRow[]>(() => selectedAggregate.value?.samples ?? []);
const selectedLocks = computed(() => selected.value ? locksFor(selected.value, observation.value) : []);
const lockSample = computed(() => selectedSamples.value.find(r => r.lockRows.length));
const lockSummary = computed(() => {
  const sample = selectedLocks.value.length ? selected.value : lockSample.value;
  if (!sample) return ['OK','EMPTY'].includes(observation.value?.evidence.locks?.status ?? '') ? '선택한 관측 시점의 Lock Wait 없음' : lockStatus.value;
  return `행 잠금 대기 관측 / Blocking Session ${[...new Set(sample.lockRows.map((r: DiagnosticRow) => r.blockingSessionId))].join(', ')}`;
});
const planSummary = computed(() => scanFinding(selected.value, latestPlan.value));
async function openObservedLocks() {
  if (!selectedLocks.value.length && lockSample.value) await choose(lockSample.value);
  openPanel('locks');
}
async function selectSample(id: number) {
  const sample = selectedSamples.value.find(r => r.observationId === id);
  if (sample) await choose(sample);
}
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
let disposed = false;
onUnmounted(() => { disposed = true; });
function sync() {
  if (disposed) return;
  const applied=appliedQuery.value;
  void router.replace({ query: { mode:applied?.mode ?? mode.value, from:applied?.from ?? from.value, to:applied?.to ?? to.value, q:filter.value || undefined, request:applied?.request || undefined, observation:observation.value?.id, execution:executionKey.value || undefined, panel:panel.value, baselineObservation:baseline.value?.observationId, baselineExecution:baseline.value ? key(baseline.value.row) : undefined } });
}
async function task(action: () => Promise<void>) {
  busy.value=true; error.value='';
  try { await action(); } catch(e) { error.value=`${getApiErrorMessage(e)} 재조회 또는 DB 접속 권한 확인 필요`; }
  finally { busy.value=false; }
}
function setObservation(value: Observation) {
  selectionVersion++; observation.value=value; executionKey.value=''; plans.value=[]; indexEvidence.value=undefined;
  traces.value=[]; tracesLoaded.value=false; blockerThread.value=undefined; chain.value=[]; refreshEvidence.value=undefined; panel.value='execution';
}
async function changeMode() {
  observations.value=[]; observation.value=undefined; executionKey.value=''; appliedQuery.value=undefined;
  await search();
}
async function search() { await task(async () => {
  const query = { mode:mode.value, from:from.value, to:to.value, request:requestFilter.value.trim() };
  if (query.mode==='past' && (!Number.isFinite(rangeTime(query.from)) || !Number.isFinite(rangeTime(query.to)) || rangeTime(query.from)>=rangeTime(query.to) || rangeTime(query.to)-rangeTime(query.from)>MAX_SEARCH_RANGE_MS)) throw new Error('조회 시작과 종료 시각 확인 필요. 최대 조회 범위 7일.');
  const result = query.mode==='live' ? [await captureObservation(db)] : await searchObservations(db,new Date(rangeTime(query.from)).toISOString(),new Date(rangeTime(query.to)).toISOString());
  observations.value=result; observation.value=undefined; executionKey.value='';
  if(result[0]) setObservation(result[0]);
  await filterRequests(query.request);
  appliedQuery.value=query; page.value=1; sync();
}); }
async function filterRequests(request = requestFilter.value.trim()) {
  requestMatches.value=null;
  if (!request) return;
  const matches = new Set<string>();
  requestMatches.value=matches;
  // 넓은 이력 구간에서도 동시 요청 수를 제한합니다. 실패를 부분 성공으로 처리하지 않고 오류로 표시합니다.
  for (let offset=0; offset<observations.value.length; offset+=REQUEST_MATCH_CONCURRENCY) {
    const results = await Promise.all(observations.value.slice(offset,offset+REQUEST_MATCH_CONCURRENCY).map(async o => {
      const keys = new Set(await matchRequestExecutions(db,o.id,request));
      return snapshotExecutions(o).filter(r => keys.has(key(r))).map(r => r.identity as string);
    }));
    results.flat().forEach(identity => matches.add(identity));
  }
  requestMatches.value=new Set(matches);
}
async function choose(r: ExecutionRow) {
  const target=observations.value.find(o=>o.id===r.observationId) ?? observation.value;
  if (!target) return;
  setObservation(target);
  executionKey.value=key(r); lastSelection.value=r.identity; panel.value='execution';
  const version=++selectionVersion; sync(); void focusHeading(true);
  await task(async () => { const [result,saved]=await Promise.all([loadPlans(db,target.id,key(r)),loadSavedIndexes(db,target.id,key(r))]); if(version===selectionVersion) { plans.value=result; indexEvidence.value=saved.at(-1); } });
}
function openPanel(value: string) { panel.value=value; sync(); void focusHeading(true); }
async function plan(estimate: boolean) { await task(async () => {
  const version=selectionVersion;
  const result=await explainExecution(db,observation.value!.id,executionKey.value,estimate);
  if(version!==selectionVersion) return;
  plans.value.push(result); openPanel('plan');
}); }
async function indexes(schema: string | null | undefined, table: string | null | undefined) {
  if (!schema || !table) return;
  indexReturnPanel.value=panel.value==='locks' ? 'locks' : 'plan';
  if(indexEvidence.value?.status==='OK' && indexEvidence.value.parameters?.[0]===schema && indexEvidence.value.parameters?.[1]===table) { openPanel('indexes'); return; }
  await task(async () => {
  const version=selectionVersion;
  const result=await inspectIndexes(db,observation.value!.id,executionKey.value,schema,table); if(version!==selectionVersion) return; indexEvidence.value=result; openPanel('indexes');
}); }
async function logs(thread: number | null | undefined, session: number | null | undefined, label: string, selectedExecution?: string, transaction?: string) {
  if (thread == null || session == null) return;
  await task(async () => {
  const version=selectionVersion;
  const result=await loadRequestTraces(db,observation.value!.id,thread,session,selectedExecution,transaction); if(version!==selectionVersion) return; traces.value=result; tracesLoaded.value=true; traceTarget.value=label; traceSession.value=session; traceTransaction.value=transaction; traceIsBlocker.value=transaction!=null; openPanel('logs');
}); }
function nextBlocker(r: DiagnosticRow) { chain.value.push(Number(r.waitingSessionId)); blockerThread.value=Number(r.blockingThreadId); }
function historyFor(thread: number | null | undefined) { if (thread == null) return []; return executions.value.filter(r => Number(r.threadId)===Number(thread)).sort((a,b) => Number(a.timerStart)-Number(b.timerStart)); }
function startTime(r: DiagnosticRow) { return r.executionStart ?? executionStart(r, observation.value); }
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
  const history=await searchObservations(db,new Date(rangeTime(from.value)).toISOString(),new Date(rangeTime(to.value)).toISOString());
  const found=new Map<string,DiagnosticRow>();
  for(const o of history.filter(o => { const identity=o.evidence.identity?.rows[0]; return identity?.serverUuid===baseline.value!.serverUuid && Math.abs(new Date(identity.bootAt ?? '').getTime()-new Date(baseline.value!.bootAt ?? '').getTime())<=BOOT_ESTIMATE_TOLERANCE_MS; })) for(const source of ['current','history','history_long']) for(const r of o.evidence[source]?.rows ?? []) {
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
      const restored=await loadObservation(db,Number(route.query.observation));
      setObservation(restored);
      observations.value=[restored];
      if(mode.value==='past') observations.value=await searchObservations(db,new Date(rangeTime(from.value)).toISOString(),new Date(rangeTime(to.value)).toISOString());
      if (!observations.value.some(o=>o.id===restored.id)) observations.value.push(restored);
      appliedQuery.value={mode:mode.value,from:from.value,to:to.value,request:requestFilter.value.trim()};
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
      <span v-if="selected && observation">선택한 관측 {{ time(observation.observedAt) }} KST</span><span v-else-if="appliedQuery">{{ appliedQuery.mode==='past' ? `조회 기간 ${time(new Date(rangeTime(appliedQuery.from)).toISOString())} ~ ${time(new Date(rangeTime(appliedQuery.to)).toISOString())}` : `최근 수집 ${time(observations[0]?.observedAt)}` }} KST</span>
    </header>
    <el-alert v-if="error" title="조회 실패. 조건 또는 DB 접속 권한 확인 후 재조회 필요" type="error" :closable="false" show-icon />
    <details v-if="error"><summary>오류 상세</summary><pre>{{ error }}</pre></details>

    <template v-if="!selected">
      <section class="surface search-card" aria-label="조회 조건">
        <div class="search-row">
          <label>조회 시점<el-select v-model="mode" aria-label="조회 시점" :disabled="busy" @change="changeMode"><el-option value="live" label="현재 조회" /><el-option value="past" label="이력" /></el-select></label>
          <label class="sql-filter">SQL<input v-model="filter" placeholder="UPDATE coupon" @input="sync" @keydown.enter="search" /></label>
          <el-button type="primary" :loading="busy" @click="search">{{ mode==='past' ? '기간 조회' : '현재 상태 수집' }}</el-button>
        </div>
        <div v-if="mode==='past'" class="date-range"><label>시작 (KST)<input v-model="from" type="datetime-local" step="1" /></label><label>종료 (KST)<input v-model="to" type="datetime-local" step="1" /></label></div>
        <div class="search-options"><label class="request-filter">Request ID / Trace ID<input v-model="requestFilter" placeholder="coupon-request-1843" @keydown.enter="search" /></label><label>최소 Duration (s)<input v-model.number="minimumDuration" type="number" min="0" step="0.1" /></label><label class="checkbox-label"><input v-model="includeDiagnostics" type="checkbox" />진단 SQL 포함</label></div>
        <p v-if="queryDirty && appliedQuery" class="pending-notice" role="status">조회 조건 변경 / 재조회 필요. 아래 목록은 이전 조회 결과.</p>
      </section>
      <section class="surface">
        <div class="section-heading"><div><h2 ref="listHeading" tabindex="-1">SQL 실행 목록</h2><p class="muted">{{ mode==='past' ? '기간 내 수집된 실행 통합 / 동일 실행 중복 제거' : '최근 수집 결과 / 자동 갱신 없음' }} / Duration 내림차순</p></div></div>
        <p v-if="observations.length>=200" class="pending-notice">스냅샷 조회 한도 200개 도달 / 전체 확인을 위한 조회 기간 축소 필요</p>
        <p class="result-count" aria-live="polite">{{ observations.length }}개 스냅샷에서 {{ number(candidates.length) }}건 표시</p>
        <p v-if="busy" role="status" class="muted">스냅샷 조회 중</p>
        <div v-else-if="!observation || !candidates.length" class="empty-state"><h3>{{ observations.length ? '조건에 맞는 실행 없음' : '해당 기간의 수집 기록 없음' }}</h3><p>기간, Request ID, SQL, 최소 Duration 확인 필요</p><el-button @click="filter=''; minimumDuration=0; requestFilter=''; search()">필터 초기화 후 조회</el-button></div>
        <p v-if="candidates.length" class="scroll-hint">표가 잘릴 경우 좌우 스크롤 / 분석 버튼은 각 행 오른쪽</p><div v-if="!busy && candidates.length" class="table-scroll" tabindex="0" aria-label="SQL 실행 목록">
          <table class="execution-table"><caption class="sr-only">SQL 실행 통계. Duration은 완료 실행 시간 또는 관측 당시 경과 시간.</caption><thead><tr><th scope="col">실행 시작 (KST 추정)</th><th scope="col">SQL</th><th scope="col" class="numeric" aria-sort="descending">Duration ↓</th><th scope="col" class="numeric">Rows Examined</th><th scope="col">진단 단서</th><th scope="col">상태 / Session</th><th scope="col" class="action-cell">분석</th></tr></thead><tbody>
            <tr v-for="r in pageRows" :key="r.identity" :class="{ 'last-selected':lastSelection===r.identity }"><td class="timestamp">{{ time(r.executionStart) }}</td><td><code class="sql-preview">{{ r.sqlText || 'SQL 미수집' }}</code></td><td class="numeric">{{ duration(r.seconds) }}</td><td class="numeric">{{ number(r.rowsExamined) }}</td><td><span :class="{ 'finding-badge':r.observedLock }">{{ r.observedLock ? 'Lock Wait 관측' : scanFinding(r).includes('의심') ? '과다 스캔 의심' : '상세 확인' }}</span></td><td><span class="status-label" :class="{warning:running(r),failed:!!r.mysqlError}">{{ executionStatus(r) }}</span><span class="cell-meta">Session {{ r.sessionId ?? '미수집' }}</span></td><td class="action-cell"><el-button :disabled="busy || queryDirty" :aria-label="`Session ${r.sessionId ?? '미수집'}, ${time(r.executionStart)}, SQL 분석`" @click="choose(r)">분석 →</el-button><span v-if="lastSelection===r.identity" class="cell-meta">최근 선택</span></td></tr>
          </tbody></table>
        </div>
        <div v-if="candidates.length>pageSize" class="pagination"><span>{{ page }} / {{ pageCount }} 페이지</span><el-button :disabled="page===1 || busy" @click="page--">이전</el-button><el-button :disabled="page>=pageCount || busy" @click="page++">다음</el-button></div>
        <details v-if="observations.length" class="evidence-group"><summary>수집 상태 및 진단 SQL</summary><details v-for="o in observations" :key="o.id"><summary>{{ time(o.observedAt) }} KST</summary><DiagnosticEvidence v-for="name in ['connection','consumers','instruments','current','history','history_long','clock']" :key="name" :evidence="o.evidence[name]" :title="sourceLabel(name)" /></details></details>
      </section>
    </template>

    <section v-else-if="observation" class="surface execution-detail">
      <div class="section-heading detail-toolbar"><el-button :disabled="busy" @click="backToList">← SQL 목록</el-button><h2 ref="detailHeading" tabindex="-1">SQL 분석 / Session {{ selected.sessionId ?? '미수집' }}</h2><label v-if="selectedSamples.length>1" class="record-picker">이 실행의 관측 기록<el-select aria-label="이 실행의 관측 기록" :disabled="busy" :model-value="observation.id" @change="selectSample"><el-option v-for="sample in selectedSamples" :key="sample.observationId" :value="sample.observationId" :label="`${time(sample.observedAt)} / ${sample.lockRows.length ? 'Lock Wait' : executionStatus(sample)}`" /></el-select></label></div>
      <pre class="selected-sql">{{ selected.sqlText || 'SQL 미수집' }}</pre>
      <div class="table-scroll" tabindex="0" aria-label="선택한 SQL 실행 통계"><table><thead><tr><th scope="col">Status</th><th scope="col" class="numeric">{{ running(selected) ? 'Elapsed Time' : 'Execution Time' }}</th><th scope="col" class="numeric">Rows Examined</th><th scope="col" class="numeric">Rows Affected</th><th scope="col">실행 시작 (추정)</th></tr></thead><tbody><tr><td><span class="status-label" :class="{warning:running(selected),failed:!!selected.mysqlError}">{{ executionStatus(selected) }}</span></td><td class="numeric">{{ duration(selected.seconds) }}</td><td class="numeric">{{ number(selected.rowsExamined) }}</td><td class="numeric">{{ number(selected.rowsAffected) }}</td><td class="timestamp">{{ time(startTime(selected)) }}</td></tr></tbody></table></div>
      <p v-if="running(selected)" class="muted">스냅샷 시점의 실행 상태 및 경과 시간</p>
      <nav class="diagnosis-nav" aria-label="SQL 분석 항목">
        <button :aria-current="panel==='execution' ? 'page' : undefined" @click="openPanel('execution')">분석 요약</button>
        <button :disabled="busy" :aria-current="panel==='locks' ? 'page' : undefined" @click="openObservedLocks">Lock Wait<span v-if="lockSample" class="count">관측</span></button>
        <button :disabled="busy" :aria-current="panel==='plan' || panel==='indexes' ? 'page' : undefined" @click="openPanel('plan')">실행계획</button>
        <button :disabled="busy || selected.sessionId==null" :aria-current="panel==='logs' ? 'page' : undefined" @click="tracesLoaded ? openPanel('logs') : logs(selected.threadId,selected.sessionId,'선택 SQL',executionKey)">Trace</button>
      </nav>

      <div v-if="panel==='execution'" class="panel-body">
        <div class="section-heading"><h2>분석 요약</h2></div>
        <div class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table><thead><tr><th scope="col">항목</th><th scope="col">관측 결과</th><th scope="col">상세</th></tr></thead><tbody>
          <tr><th scope="row">Lock Wait</th><td>{{ lockSummary }}<span v-if="lockSample && !selectedLocks.length" class="cell-meta">과거 관측 {{ time(lockSample.observedAt) }} KST / 현재 선택한 관측과 별도</span></td><td class="action-cell"><el-button :type="lockSample ? 'primary' : 'default'" :disabled="busy" @click="openObservedLocks">{{ lockSample ? '차단 세션 분석 →' : 'Lock Wait 상세' }}</el-button></td></tr>
          <tr><th scope="row">실행계획</th><td>{{ planSummary }}<span class="cell-meta">{{ number(selected.rowsAffected) }}행 변경 / {{ number(selected.rowsExamined) }}행 검사</span></td><td class="action-cell"><el-button :type="!lockSample && planSummary.includes('의심') ? 'primary' : 'default'" @click="openPanel('plan')">실행계획 분석 →</el-button></td></tr>
        </tbody></table></div>
        <DiagnosticEvidence :evidence="observation.evidence[selected.source]" :selected-rows="rows(selected.source).filter(r=>key(r)===executionKey)" selection-label="선택한 SQL 실행" />
        <details><summary>Query Digest 누적 통계</summary><p class="muted">동일 SQL 패턴의 누적값 / 선택한 개별 실행과 별도 집계</p><div v-if="digest" class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table><thead><tr><th class="numeric">Executions</th><th class="numeric">Rows Examined 합계</th><th class="numeric">평균 Execution Time</th></tr></thead><tbody><tr><td class="numeric">{{ number(digest.executionCount) }}</td><td class="numeric">{{ number(digest.totalRowsExamined) }}</td><td class="numeric">{{ duration(digest.averageSeconds) }}</td></tr></tbody></table></div><p v-else class="muted">수집된 통계 없음</p><DiagnosticEvidence :evidence="observation.evidence.digests" :selected-rows="digest ? [digest] : []" selection-label="선택한 Query Digest" /></details>
        <details><summary>개선 전후 비교</summary><div class="date-range"><label>시작<input v-model="from" type="datetime-local" /></label><label>종료<input v-model="to" type="datetime-local" /></label></div><div class="action-row"><el-button @click="selectBaseline">비교 기준 저장</el-button><el-button v-if="baseline" :disabled="busy" @click="compare">결과 비교</el-button></div><p v-if="baseline" class="muted">기준 스냅샷 {{ time(baseline.at) }} KST</p></details>
      </div>
      <div v-else-if="panel==='locks'" class="panel-body">
        <div class="section-heading"><h2>Lock Wait / Session {{ selected.sessionId }}</h2><el-button :disabled="busy" @click="refreshLock">현재 상태 확인</el-button></div>
        <p v-if="chain.length" class="muted">Blocking Chain {{ chain.join(' → ') }} → {{ locks[0]?.waitingSessionId ?? '추가 기록 없음' }}</p>
        <p v-if="!locks.length" class="empty-state">{{ ['OK','EMPTY'].includes(observation.evidence.locks?.status ?? '') ? '선택한 SQL의 스냅샷 내 Lock Wait 없음' : lockStatus }}</p>
        <article v-for="(lock,i) in locks" :key="i" class="lock-record">
          <div class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table><thead><tr><th scope="col">항목</th><th scope="col">Waiting Session</th><th scope="col">Blocking Session</th></tr></thead><tbody>
            <tr><th scope="row">Session ID</th><td>{{ lock.waitingSessionId ?? '미수집' }}</td><td>{{ lock.blockingSessionId ?? '미수집' }}</td></tr>
            <tr><th scope="row">Transaction ID</th><td>{{ lock.waitingTransactionId ?? '미수집' }}</td><td>{{ lock.blockingTransactionId ?? '미수집' }}</td></tr>
            <tr><th scope="row">Lock Wait 시작</th><td class="timestamp">{{ time(lock.waitStartedAt) }}</td><td>해당 없음</td></tr>
            <tr><th scope="row">Transaction 시작</th><td>미수집</td><td class="timestamp">{{ time(lock.transactionStartedAt) }}</td></tr>
            <tr><th scope="row">Lock Mode</th><td>{{ lock.waitingLockMode ?? '미수집' }}</td><td>{{ lock.blockingLockMode ?? '미수집' }}</td></tr>
          </tbody></table></div>
          <p v-if="released(lock)" class="finding-line">Blocking Session {{ lock.blockingSessionId }}의 Lock Wait 해제 확인 / 스냅샷 보존</p>
          <div class="table-scroll target-table" tabindex="0" aria-label="잠금 대상 표"><table><thead><tr><th scope="col">Table</th><th scope="col">Index</th><th scope="col">Lock Data</th></tr></thead><tbody><tr><td>{{ lock.schemaName }}.{{ lock.tableName }}</td><td><button class="text-link" :disabled="busy || !lock.schemaName || !lock.tableName" @click="indexes(lock.schemaName,lock.tableName)">{{ lock.indexName ?? '인덱스 구성' }}</button></td><td>{{ lock.lockData ?? '미수집' }}</td></tr></tbody></table></div>
          <div class="action-row"><el-button type="primary" :disabled="busy || lock.blockingSessionId==null" @click="logs(lock.blockingThreadId,lock.blockingSessionId,'Blocking Session',undefined,String(lock.blockingTransactionId))">차단 세션 {{ lock.blockingSessionId }}의 Trace →</el-button><el-button v-if="rows('locks').some(r=>Number(r.waitingThreadId)===Number(lock.blockingThreadId))" :disabled="chain.includes(Number(lock.blockingSessionId))" @click="nextBlocker(lock)">다음 Blocking Session</el-button></div>
          <details><summary>차단 세션 {{ lock.blockingSessionId }}의 SQL 이력</summary><p class="muted">{{ lock.blockingSql ? '스냅샷 시점의 실행 SQL' : 'Idle Transaction / Lock 보유' }}</p><pre v-if="lock.blockingSql">{{ lock.blockingSql }}</pre><div v-if="historyFor(lock.blockingThreadId).length" class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table><thead><tr><th>실행 시작 (추정)</th><th>SQL</th><th class="numeric">Duration</th><th>Status</th></tr></thead><tbody><tr v-for="r in historyFor(lock.blockingThreadId)" :key="key(r)"><td class="timestamp">{{ time(startTime(r)) }}</td><td><code>{{ r.sqlText }}</code></td><td class="numeric">{{ duration(r.seconds) }}</td><td>{{ executionStatus(r) }}</td></tr></tbody></table></div><p v-else class="muted">수집된 SQL 이력 없음</p></details>
        </article>
        <p v-if="refreshEvidence" class="muted">재확인 {{ time(refreshEvidence.observedAt) }} KST / {{ status(refreshEvidence.evidence.locks) }}</p>
        <details class="evidence-group"><summary>진단 SQL 및 원본 결과</summary><DiagnosticEvidence :evidence="observation.evidence.locks" :selected-rows="locks" selection-label="선택한 차단 관계" title="Lock Wait" /><DiagnosticEvidence :evidence="observation.evidence.transactions" :selected-rows="rows('transactions').filter(r=>locks.some(l=>String(l.blockingTransactionId)===String(r.transactionId) || String(l.waitingTransactionId)===String(r.transactionId)))" selection-label="선택한 트랜잭션" title="Transaction" /><DiagnosticEvidence :evidence="observation.evidence.history" :selected-rows="rows('history').filter(r=>locks.some(l=>String(l.blockingThreadId)===String(r.threadId)))" selection-label="차단 세션 SQL 이력" title="SQL 이력" /><DiagnosticEvidence :evidence="refreshEvidence?.evidence.locks" title="현재 상태" /></details>
      </div>
      <div v-else-if="panel==='plan'" class="panel-body">
        <div class="section-heading"><h2>실행계획</h2><div class="action-row"><el-button v-if="running(selected)" :disabled="busy" @click="plan(false)">EXPLAIN FOR CONNECTION</el-button><el-button type="primary" :loading="busy" @click="plan(true)">예상 계획 조회 (EXPLAIN)</el-button></div></div>
        <p class="finding-line">{{ planSummary }}<span class="cell-meta">{{ number(selected.rowsAffected) }}행 변경 / {{ number(selected.rowsExamined) }}행 검사. 실행 통계와 실행계획은 별도 시점의 근거.</span></p><p v-if="!plans.length" class="empty-state">저장된 실행계획 없음 / 상단 EXPLAIN으로 현재 조건의 예상 계획 조회</p>
        <template v-if="latestPlan"><p class="muted">{{ latestPlan.question.includes('예상') ? '저장된 예상 실행계획 / 조회 당시 조건' : '저장된 런타임 실행계획' }} / {{ time(latestPlan.observedAt) }} KST</p><p v-if="latestPlan.status!=='OK'" class="pending-notice">{{ status(latestPlan) }}<span v-if="latestPlan.message" class="cell-meta">{{ latestPlan.message }}</span></p><div class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table v-if="latestPlan.status==='OK' && latestPlan.rows.length"><thead><tr><th>Table</th><th>Access Type</th><th>Index</th><th class="numeric">Estimated Rows</th></tr></thead><tbody><tr v-for="(r,j) in latestPlan.rows" :key="j"><td>{{ r.table ?? '미수집' }}</td><td>{{ r.type ?? '미수집' }}</td><td><button v-if="r.table" class="text-link" :disabled="busy || !selected.schemaName" @click="indexes(selected.schemaName,r.table)">{{ r.key ?? '인덱스 없음' }} / 구성 보기 →</button><span v-else>미수집</span></td><td class="numeric">{{ number(r.rows) }}</td></tr></tbody></table></div><DiagnosticEvidence :evidence="latestPlan" /></template>
        <details v-if="plans.length>1"><summary>이전 실행계획</summary><DiagnosticEvidence v-for="(p,i) in plans.slice(0,-1)" :key="i" :evidence="p" :title="time(p.observedAt)" /></details>
      </div>
      <div v-else-if="panel==='indexes'" class="panel-body"><div class="section-heading"><h2>인덱스 구성</h2><el-button @click="openPanel(indexReturnPanel)">← {{ indexReturnPanel==='locks' ? 'Lock Wait' : '실행계획' }}</el-button></div><p class="muted">저장된 인덱스 구성 / 조회 {{ time(indexEvidence?.observedAt) }} KST</p><p v-if="indexEvidence?.status!=='OK'">{{ status(indexEvidence) }}</p><div class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table v-if="indexEvidence?.rows.length"><thead><tr><th>Index</th><th class="numeric">Sequence</th><th>Column</th></tr></thead><tbody><tr v-for="(r,i) in indexEvidence.rows" :key="i"><td>{{ r.indexName }}</td><td class="numeric">{{ r.columnOrder }}</td><td>{{ r.columnName }}</td></tr></tbody></table></div><DiagnosticEvidence :evidence="indexEvidence" /></div>
      <div v-else-if="panel==='logs'" class="panel-body"><div class="section-heading"><h2>{{ traceIsBlocker ? '차단 세션' : '선택 SQL' }} {{ traceSession }}의 Trace</h2><el-button v-if="traceIsBlocker" @click="openPanel('locks')">← Lock Wait</el-button></div><div class="trace-context"><strong>분석 대상: {{ traceTarget }} / Session {{ traceSession }}</strong><span v-if="traceTransaction">Transaction {{ traceTransaction }}</span><span>기준 SQL: Session {{ selected.sessionId }} / 관측 {{ time(observation.observedAt) }} KST</span></div><div class="action-row"><el-button :disabled="busy || selected.sessionId==null" @click="logs(selected.threadId,selected.sessionId,'선택 SQL',executionKey)">선택 SQL {{ selected.sessionId }}의 Trace</el-button><el-button v-for="l in selectedLocks" :key="String(l.blockingTransactionId)" :disabled="busy || l.blockingSessionId==null" @click="logs(l.blockingThreadId,l.blockingSessionId,'Blocking Session',undefined,String(l.blockingTransactionId))">차단 세션 {{ l.blockingSessionId }}의 Trace</el-button></div><p v-if="tracesLoaded && !traces.length" class="empty-state">연계 Trace 없음 / 애플리케이션 Trace 수집 필요</p><article v-for="(trace,i) in traces" :key="i" class="trace-record"><h3>Request ID {{ trace.requestId }}</h3><div class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table><thead><tr><th>Span</th><th>시작</th><th>종료</th><th class="numeric">Duration</th></tr></thead><tbody><tr v-for="(span,j) in trace.spans" :key="j"><td>{{ span.name }}</td><td class="timestamp">{{ time(span.startedAt) }}</td><td class="timestamp">{{ time(span.endedAt) }}</td><td class="numeric">{{ duration((new Date(span.endedAt).getTime()-new Date(span.startedAt).getTime())/1000) }}</td></tr></tbody></table></div><details><summary>원본 Trace</summary><pre>{{ JSON.stringify(trace,null,2) }}</pre></details></article></div>
      <div v-else-if="panel==='compare' && baseline" class="panel-body"><h2>개선 전후 비교</h2><p class="muted">동일 SQL의 완료 실행 기준 / 서버 재시작 이후 비교 제외</p><div class="table-scroll" tabindex="0" aria-label="진단 결과 표"><table><thead><tr><th>스냅샷</th><th class="numeric">Execution Time</th><th class="numeric">Rows Examined</th></tr></thead><tbody><tr><td>비교 기준 {{ time(baseline.at) }}</td><td class="numeric">{{ duration(baseline.row.seconds) }}</td><td class="numeric">{{ number(baseline.row.rowsExamined) }}</td></tr><tr v-for="(r,i) in compareRows" :key="i"><td>{{ time(r.at) }}</td><td class="numeric">{{ duration(r.seconds) }}</td><td class="numeric">{{ number(r.rowsExamined) }}</td></tr></tbody></table></div><p v-if="!compareRows.length" class="empty-state">비교 가능한 실행 없음 / 기간 변경 또는 추가 수집 필요</p></div>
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
input,select { width:100%; min-width:0; background:var(--surface); color:var(--text); border:1px solid #858585; border-radius:4px; padding:8px 10px; min-height:36px; font:inherit; }
.investigation :deep(.el-select__wrapper) { min-height:36px; box-shadow:0 0 0 1px #858585 inset; font-size:12px; }
.investigation :deep(.el-select__wrapper.is-focused) { box-shadow:0 0 0 2px var(--accent) inset; }
.date-range { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:16px; margin-block:16px; }
.search-extra { margin-bottom:0; padding-top:16px; border-top:1px solid var(--line); } .search-extra label { max-width:480px; margin-top:16px; }
.record-picker { max-width:360px; margin-bottom:20px; }
.table-scroll { overflow:auto; min-width:0; } table { width:100%; border-collapse:collapse; font-size:13px; font-variant-numeric:tabular-nums; }
th,td { padding:12px 14px; border:1px solid #c9cdd2; text-align:start; vertical-align:top; } thead th { background:#edf0f3; color:var(--muted); font-size:12px; font-weight:600; white-space:nowrap; } tbody th { font-weight:500; color:var(--muted); width:180px; }
.numeric { text-align:end; white-space:nowrap; } .timestamp { white-space:nowrap; font-variant-numeric:tabular-nums; }
.execution-table { min-width:1100px; } .execution-table td { vertical-align:middle; } .execution-table th:nth-child(2) { min-width:240px; width:30%; } .execution-table tbody tr:hover { background:var(--canvas); }
.sql-link { width:100%; min-width:180px; text-align:start; border:0; background:none; color:var(--accent); cursor:pointer; font:12px/1.6 ui-monospace,SFMono-Regular,monospace; padding:2px 0; display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; overflow-wrap:anywhere; }
.sql-link:hover { text-decoration:underline; } .status-label { display:inline-block; padding:3px 8px; border-radius:4px; background:var(--canvas); font-size:12px; white-space:nowrap; } .status-label.warning { background:#fff5db; color:#805500; } .status-label.failed { background:#fff0f0; color:#a62929; }
.pagination { display:flex; align-items:center; justify-content:flex-end; gap:12px; margin-top:20px; color:var(--muted); font-size:12px; }
pre { white-space:pre-wrap; overflow-wrap:anywhere; font:12px/1.7 ui-monospace,SFMono-Regular,monospace; padding:16px; background:var(--canvas); max-height:320px; overflow:auto; } code { font-size:12px; overflow-wrap:anywhere; } .selected-sql { margin:0 0 20px; }
.diagnosis-nav { display:flex; gap:8px; border-bottom:1px solid var(--line); margin-top:24px; overflow:auto; }
.diagnosis-nav button { color:var(--muted); background:none; border:1px solid #858585; border-bottom:3px solid transparent; border-radius:4px 4px 0 0; padding:10px 16px; cursor:pointer; white-space:nowrap; font:inherit; }
.diagnosis-nav [aria-current] { border-bottom-color:var(--accent); background:#e9edf2; color:var(--accent); font-weight:600; } .count { margin-inline-start:8px; }
.panel-body { padding-top:24px; } .target-table { margin-top:20px; } .finding-line { padding:12px 16px; background:var(--canvas); font-weight:500; }
.action-row { display:flex; flex-wrap:wrap; gap:12px; margin-block:20px; } .section-heading .action-row { margin:0; }
.el-button { border-color:#858585; margin:0; white-space:normal; height:auto; min-height:36px; line-height:1.4; padding:8px 12px; max-width:100%; }
.text-link { border:1px solid #858585; border-radius:4px; background:white; text-decoration:none; min-height:34px; cursor:pointer; text-align:start; color:var(--accent); padding:6px 10px; font:inherit; }
details { margin-top:20px; } summary { cursor:pointer; font-size:13px; font-weight:500; padding-block:4px; } .evidence-group { padding-top:16px; border-top:1px solid var(--line); }
.lock-record + .lock-record,.trace-record + .trace-record { margin-top:28px; border-top:1px solid var(--line); padding-top:28px; }
.empty-state { padding:40px 16px; text-align:center; color:var(--muted); } button:disabled { cursor:not-allowed; opacity:.6; } :focus-visible { outline:2px solid var(--accent); outline-offset:3px; }
.search-options { display:grid; grid-template-columns:minmax(0,2fr) minmax(130px,1fr) auto; gap:16px; align-items:end; margin-top:16px; }
.checkbox-label { display:flex; align-items:center; gap:8px; min-height:36px; } .checkbox-label input { width:18px; min-height:18px; accent-color:var(--accent); }
.cell-meta { display:block; margin-top:6px; font-size:12px; color:var(--muted); font-weight:400; }
.sql-preview { display:-webkit-box; -webkit-line-clamp:2; -webkit-box-orient:vertical; overflow:hidden; min-width:200px; line-height:1.6; }
.action-cell { text-align:center; min-width:115px; } tbody tr:nth-child(even) { background:#fafbfc; } tbody tr.last-selected { background:#e8eef5; }
.finding-badge { padding:4px 6px; background:#fff3d4; color:#705000; font-weight:600; white-space:nowrap; }
.detail-toolbar h2 { flex:1; } .record-picker { margin:0; width:340px; max-width:100%; }
.pending-notice { padding:12px; background:#fff3d4; color:#705000; border:1px solid #b79a55; }
.result-count { color:var(--muted); font-size:12px; } .trace-context { display:grid; gap:6px; padding:16px; border:1px solid #858585; border-inline-start:4px solid var(--accent); background:#f2f4f7; }
.scroll-hint { display:none; color:var(--muted); font-size:12px; } @media(max-width:1250px) { .scroll-hint { display:block; } }
.sr-only { position:absolute; width:1px; height:1px; padding:0; overflow:hidden; clip:rect(0,0,0,0); white-space:nowrap; border:0; }
@media(max-width:800px) { .search-options { grid-template-columns:minmax(0,1fr); } .detail-toolbar .record-picker { width:100%; max-width:none; } .action-cell .el-button { min-width:75px; } }
@media(max-width:600px) { .surface { padding:16px; } .search-row { flex-wrap:wrap; } .search-row>label:first-child { flex-basis:100%; } .search-row .sql-filter { min-width:130px; } .date-range { grid-template-columns:minmax(0,1fr); } .diagnosis-nav { gap:8px; } input,select { font-size:16px; } th,td { padding:12px; } .page-context>span { overflow-wrap:anywhere; } }
</style>
