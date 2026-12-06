<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { getDatabaseInstance } from '../api/databaseApi';
import { getApiErrorMessage } from '../api/http';
import { captureObservation, loadObservation, searchObservations, loadPlans, matchRequestExecutions, loadSavedIndexes, explainExecution, inspectIndexes, loadRequestTraces } from '../api/investigationApi';
import type { DiagnosticRow, Observation, Evidence, RequestTrace } from '../types/investigation';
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
const number = (v: unknown) => v == null ? '미수집' : Number(v).toLocaleString('ko-KR', { maximumFractionDigits: 6 });
const time = (v: unknown) => v ? new Date(String(v)).toLocaleString('ko-KR', { hour12: false }) : '미수집';
const running = (r: DiagnosticRow) => r.endEventId == null;
const executions = computed(() => {
  const all = new Map<string, DiagnosticRow>();
  for (const source of ['current', 'history', 'history_long']) for(const r of rows(source)) {
    if (!all.has(key(r))) all.set(key(r), { ...r, source });
  }
  return [...all.values()].sort((a,b) => Number(b.seconds ?? 0)-Number(a.seconds ?? 0));
});
const candidates = computed(() => executions.value.filter(r => String(r.sqlText ?? '').toLowerCase().includes(filter.value.toLowerCase()) && (!requestMatches.value || requestMatches.value.has(key(r)))));
const selected = computed(() => executions.value.find(r => key(r) === executionKey.value));
const selectedLocks = computed(() => rows('locks').filter(r => String(r.waitingThreadId) === String(selected.value?.threadId) && Number(r.waitingEventId) >= Number(selected.value?.eventId) && (selected.value?.endEventId == null || Number(r.waitingEventId) <= Number(selected.value.endEventId))));
const locks = computed(() => blockerThread.value == null ? selectedLocks.value : rows('locks').filter(r => Number(r.waitingThreadId) === blockerThread.value));
const digest = computed(() => rows('digests').find(r => r.digest === selected.value?.digest));
const latestPlan = computed(() => plans.value.at(-1));
const lockStatus = computed(() => {
  const e = observation.value?.evidence.locks;
  if (!e) return '당시 수집하지 않음';
  if (e.status === 'EMPTY') return mode.value === 'live' ? '현재 대기 없음 (이 관측 시각 기준)' : '당시 수집된 대기 없음';
  return status(e);
});
function status(e?: Evidence) { return ({ OK:'조회 완료', EMPTY:'조회 결과 없음', PARTIAL:'일부 수집 · 설정 확인 필요', DISABLED:'수집 비활성', PERMISSION_DENIED:'조회 권한 부족', ENDED:'실행 종료', UNAVAILABLE:'추가 정보 필요', UNSUPPORTED:'지원하지 않는 조회', ERROR:'조회 실패' } as Record<string,string>)[e?.status ?? ''] ?? '당시 수집하지 않음'; }
function sync() {
  void router.replace({ query: { mode:mode.value, from:from.value, to:to.value, q:filter.value || undefined, request:requestFilter.value || undefined, observation:observation.value?.id, execution:executionKey.value || undefined, panel:panel.value, baselineObservation:baseline.value?.observationId, baselineExecution:baseline.value ? key(baseline.value.row) : undefined } });
}
async function task(action: () => Promise<void>) {
  busy.value=true; error.value='';
  try { await action(); } catch(e) { error.value=`${getApiErrorMessage(e)} 다시 조회하거나 DB 연결·권한을 확인하세요.`; }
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
    }
  });
});
</script>

<template>
  <div class="investigation" :aria-busy="busy">
    <header class="investigation-heading">
      <div><router-link :to="`/databases/${db}`">← DB 상세</router-link><h1>이 요청은 왜 느렸을까?</h1><p>느린 실행에서 차단 트랜잭션, 실행계획, 요청 로그까지 이어서 확인합니다.</p></div>
      <el-tag effect="plain">{{ dbName }} · DB {{ db }}</el-tag>
    </header>
    <section class="investigation-card" aria-label="진단 범위 선택">
      <div class="scope-grid">
        <label>진단 시점<select v-model="mode" @change="sync"><option value="live">지금 발생 중</option><option value="past">지난 시각 조회</option></select></label>
        <label>시작 시각 (로컬)<input v-model="from" type="datetime-local" step="1" /></label>
        <label>종료 시각 (로컬)<input v-model="to" type="datetime-local" step="1" /></label>
        <label>요청 ID 또는 trace ID<input v-model="requestFilter" placeholder="coupon-request-209" /></label>
        <label>SQL 일부<input v-model="filter" placeholder="UPDATE coupon" @input="sync" /></label>
        <el-button type="primary" :loading="busy" @click="search">{{ mode==='live' ? '지금 관측하고 진단하기' : '당시 관측 기록 찾기' }}</el-button>
      </div>
      <p class="muted">{{ mode==='live' ? '조회 순간의 현재 실행과 최근 완료 이력을 저장합니다. 시작·종료 시각은 과거 조회와 개선 비교에 사용합니다.' : '선택한 시간대에 저장한 관측만 조회합니다. 표본 사이의 실행·대기는 수집되지 않았을 수 있습니다. 최대 200개 관측 / 7일.' }}</p>
    </section>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <section v-if="!observation" class="investigation-card empty-state"><h2>{{ mode==='past' ? '당시 수집하지 않음' : 'DB와 진단 시점을 선택하세요' }}</h2><p>{{ mode==='past' ? '이 범위에 저장한 관측이 없습니다. 장애가 없었다는 뜻은 아닙니다. 시간 범위를 바꾸거나 수집 설정을 확인하세요.' : '관측을 시작하면 실행 목록과 다음 진단을 함께 확인할 수 있습니다.' }}</p></section>
    <template v-if="observation">
      <section class="context-bar" aria-label="유지되는 진단 맥락">
        <strong>{{ dbName }}</strong><span>{{ mode==='past' ? '당시 관측' : '선택한 관측' }} {{ time(observation.observedAt) }}</span><span>관측 #{{ observation.id }}</span><span v-if="selected">세션 {{ selected.sessionId ?? '종료 · 번호 미수집' }} · 실행 {{ executionKey }}</span>
        <label v-if="observations.length>1">다른 관측 <select :disabled="busy" :value="observation.id" @change="changeObservation(Number(($event.target as HTMLSelectElement).value))"><option v-for="o in observations" :key="o.id" :value="o.id">{{ time(o.observedAt) }} · #{{ o.id }}</option></select></label>
      </section>
      <div class="investigation-columns">
        <section class="investigation-card execution-list">
          <h2>1. 느린 SQL 실행 선택</h2><p class="muted">개별 실행 {{ candidates.length }}건 · 소요 시간순 · 각 수집원 최대 500행</p>
          <p v-if="!candidates.length">조건에 맞는 수집 실행이 없습니다. SQL·요청 필터 또는 시각을 바꾸세요. 요청 검색에는 연결된 로그가 필요합니다.</p>
          <div class="execution-options">
            <button v-for="r in candidates" :key="key(r)" class="execution-option" :class="{active:executionKey===key(r)}" :aria-pressed="executionKey===key(r)" :disabled="busy" @click="choose(r)">
              <span><strong>{{ number(r.seconds) }}초</strong> · {{ running(r) ? '관측 당시 실행 중' : r.mysqlError ? `실패 · MySQL ${r.mysqlError}` : '완료' }}</span><span class="muted">세션 {{ r.sessionId ?? '종료 · 번호 미수집' }} · {{ number(r.rowsExamined) }}행 검사</span><code>{{ r.sqlText }}</code>
            </button>
          </div>
          <details class="collection-details"><summary>수집 상태와 실행 목록 근거</summary><template v-for="name in ['connection','consumers','instruments','current','history','history_long','clock']" :key="name"><p v-if="observation.evidence[name]">{{ name }} · {{ status(observation.evidence[name]) }}</p><DiagnosticEvidence :evidence="observation.evidence[name]" /></template></details>
        </section>
        <section class="investigation-card diagnostic-detail">
          <template v-if="selected">
            <h2>2. 근거를 따라 원인 확인</h2>
            <div class="metric-grid"><div><span>{{ running(selected) ? '관측 시점까지 경과' : '완료까지 소요' }}</span><strong>{{ number(selected.seconds) }}초</strong></div><div><span>개별 실행 결과</span><strong>{{ number(selected.rowsAffected) }}행 변경 / {{ number(selected.rowsExamined) }}행 검사</strong></div><div><span>실행 시작 (타이머 환산 · 추정)</span><strong>{{ time(startTime(selected)) }}</strong></div></div>
            <pre class="selected-sql">{{ selected.sqlText }}</pre>
            <p class="muted">{{ selected.schemaName ?? '스키마 미수집' }} · 내부 스레드 {{ selected.threadId }} · 이벤트 {{ selected.eventId }} · {{ lockStatus }}</p>
            <nav class="diagnosis-nav" aria-label="같은 실행의 다른 진단">
              <button :aria-current="panel==='execution' ? 'page' : undefined" @click="openPanel('execution')">실행 통계</button>
              <button :aria-current="panel==='locks' ? 'page' : undefined" @click="openPanel('locks')">차단 트랜잭션{{ selectedLocks.length ? ` ${selectedLocks.length}건` : '' }}</button>
              <button :aria-current="panel==='plan' ? 'page' : undefined" @click="openPanel('plan')">실행계획</button>
              <button :disabled="busy || selected.sessionId==null" @click="logs(selected.threadId, selected.sessionId, '선택한 SQL', executionKey)">요청 로그</button>
            </nav>
            <div v-if="panel==='execution'">
              <h3>확인한 사실과 다음 진단</h3>
              <div v-if="selectedLocks.length" class="finding"><strong>다른 트랜잭션의 잠금을 기다렸습니다.</strong><p>이 관측에서 {{ selectedLocks.length }}개의 차단 관계를 확인했습니다.</p><el-button type="primary" @click="openPanel('locks')">차단 트랜잭션 보기</el-button></div>
              <div class="finding"><strong>{{ running(selected) ? '관측 당시 SQL이 실행 중이었습니다.' : `${number(selected.rowsAffected)}행 변경을 위해 ${number(selected.rowsExamined)}행을 검사했습니다.` }}</strong><p>검사 행 수는 이 실행 한 번의 값입니다. 잠금 대기와 읽기 범위 문제를 함께 확인할 수 있습니다.</p><el-button :disabled="busy" @click="plan(!running(selected))">{{ running(selected) ? '현재 실행계획 보기' : '실행 통계와 예상 계획 보기' }}</el-button><p class="muted">현재 계획은 실행이 계속되고 지원 조건을 충족할 때 조회됩니다. Prepared statement는 지원되지 않을 수 있습니다.</p></div>
              <div class="finding"><strong>DB 시간만으로 전체 요청 지연을 설명할 수 있나요?</strong><p>연결 획득·외부 호출·COMMIT 전후는 요청 로그가 필요합니다.</p><el-button :disabled="busy || selected.sessionId==null" @click="logs(selected.threadId,selected.sessionId,'선택한 SQL',executionKey)">요청 로그 보기</el-button></div>
              <details><summary>같은 SQL 패턴의 누적 통계 (개별 실행과 별도)</summary><p v-if="digest">{{ number(digest.executionCount) }}회 실행 합계 {{ number(digest.totalRowsExamined) }}행 검사 · 평균 {{ number(digest.averageSeconds) }}초</p><p v-else>이 패턴의 누적 통계를 수집하지 못했습니다.</p><DiagnosticEvidence :evidence="observation.evidence.digests" /></details>
              <DiagnosticEvidence :evidence="observation.evidence[selected.source]" />
              <div class="action-row"><el-button @click="selectBaseline">이 실행을 개선 전 기준으로 저장</el-button><el-button v-if="baseline" :disabled="busy" @click="compare">같은 조건으로 개선 후 비교</el-button></div>
            </div>
            <div v-else-if="panel==='locks'">
              <h3>누가 이 SQL을 막고 있나?</h3><p v-if="chain.length">차단 경로: {{ chain.join(' → ') }} → {{ locks[0]?.waitingSessionId ?? '더 이상 수집된 차단 없음' }}</p>
              <p v-if="!locks.length">{{ lockStatus }}. 선택한 실행에 연결된 차단 관계가 이 관측에 없습니다.</p>
              <article v-for="(lock,i) in locks" :key="i" class="finding">
                <div class="lock-pair"><div><span>대기 세션</span><h3>{{ lock.waitingSessionId }}</h3><p>대기 시작 {{ time(lock.waitStartedAt) }}</p><p>트랜잭션 {{ lock.waitingTransactionId }}</p></div><div><span>직접 차단한 세션</span><h3>{{ lock.blockingSessionId }}</h3><p>트랜잭션 시작 {{ time(lock.transactionStartedAt) }}</p><p>트랜잭션 {{ lock.blockingTransactionId }}</p></div></div>
                <p v-if="released(lock)" class="finding-note">조회 당시 세션 {{ lock.blockingSessionId }}이 차단 중이었으며 현재 차단 관계는 종료됨. 처음 관측한 근거는 보존됩니다.</p>
                <details open><summary>잠금 대상 보기</summary><p>{{ lock.schemaName }}.{{ lock.tableName }} · 인덱스 {{ lock.indexName ?? '미수집' }}</p><p>대기 잠금 {{ lock.waitingLockMode }} / 보유 잠금 {{ lock.blockingLockMode }} · 대상 {{ lock.lockData ?? '미수집' }}</p><el-button :disabled="busy" @click="indexes(lock.schemaName,lock.tableName)">이 테이블에 어떤 인덱스가 있나?</el-button></details>
                <details open><summary>차단 세션의 SQL 이력 보기</summary><p>{{ lock.blockingSql || '현재 실행 SQL 없음 · 관측 당시 열린 트랜잭션이 잠금을 보유했습니다.' }}</p><ol class="sql-history"><li v-for="r in historyFor(lock.blockingThreadId)" :key="key(r)"><span>{{ time(startTime(r)) }} · {{ running(r) ? '실행 중' : '완료' }} · {{ number(r.seconds) }}초</span><pre>{{ r.sqlText }}</pre></li></ol><p v-if="!historyFor(lock.blockingThreadId).length">최근 SQL 이력이 수집되지 않았습니다. 수집 설정과 보존 범위를 확인하세요.</p></details>
                <div class="action-row"><el-button v-if="rows('locks').some(r=>Number(r.waitingThreadId)===Number(lock.blockingThreadId))" :disabled="chain.includes(Number(lock.blockingSessionId))" @click="nextBlocker(lock)">다음 차단 세션 보기</el-button><el-button :disabled="busy || lock.blockingSessionId==null" @click="logs(lock.blockingThreadId,lock.blockingSessionId,`차단 트랜잭션 ${lock.blockingTransactionId}`,undefined,String(lock.blockingTransactionId))">이 트랜잭션의 요청 로그 보기</el-button></div>
              </article>
              <el-button :disabled="busy" @click="refreshLock">현재도 차단 중인지 다시 확인</el-button>
              <p v-if="refreshEvidence">재확인 {{ time(refreshEvidence.observedAt) }} · {{ status(refreshEvidence.evidence.locks) }}</p>
              <DiagnosticEvidence :evidence="observation.evidence.locks" /><DiagnosticEvidence :evidence="observation.evidence.transactions" /><DiagnosticEvidence :evidence="observation.evidence.history" /><DiagnosticEvidence :evidence="refreshEvidence?.evidence.locks" />
            </div>
            <div v-else-if="panel==='plan'">
              <h3>어떤 경로로 데이터를 읽나?</h3><p>저장한 계획과 현재 다시 구한 계획의 관측 시각을 구분해 확인하세요. 원래 UPDATE를 재실행하지 않습니다.</p>
              <div class="action-row"><el-button v-if="running(selected)" :disabled="busy" @click="plan(false)">현재 실행계획 보기</el-button><el-button :disabled="busy" @click="plan(true)">현재 조건으로 예상 계획 조회</el-button></div>
              <p v-if="!plans.length">당시 저장한 계획이 없습니다. SQL 원문과 바인딩 값이 확보되면 현재 조건의 예상 계획을 조회할 수 있습니다.</p>
              <template v-for="(p,i) in plans" :key="i"><h4>{{ p.question }}</h4><p>{{ status(p) }} · {{ time(p.observedAt) }}</p><p v-if="p.message">{{ p.message }}</p><div class="table-scroll"><table v-if="p.status==='OK' && p.rows.length"><thead><tr><th>테이블</th><th>접근 방식</th><th>선택 인덱스</th><th>예상 검사 행</th></tr></thead><tbody><tr v-for="(r,j) in p.rows" :key="j"><td><button v-if="r.table" class="text-link" :disabled="busy || !selected.schemaName" @click="indexes(selected.schemaName,r.table)">{{ r.table }} · 인덱스 구성 보기</button><span v-else>미수집</span></td><td>{{ r.type ?? '미수집' }}</td><td>{{ r.key ?? '선택 안 됨' }}</td><td>{{ number(r.rows) }}</td></tr></tbody></table></div><DiagnosticEvidence :evidence="p" /></template>
            </div>
            <div v-else-if="panel==='indexes'">
              <h3>인덱스 구성과 조건 컬럼 비교</h3><p>위 SQL의 WHERE·JOIN 컬럼을 아래 인덱스 컬럼 순서와 대조하세요. 현재 시점의 구성입니다.</p><p>{{ status(indexEvidence) }} · {{ time(indexEvidence?.observedAt) }}</p><div class="table-scroll"><table><thead><tr><th>테이블</th><th>인덱스</th><th>순서</th><th>컬럼</th><th>고유 여부</th></tr></thead><tbody><tr v-for="(r,i) in indexEvidence?.rows" :key="i"><td>{{ r.schemaName }}.{{ r.tableName }}</td><td>{{ r.indexName }}</td><td>{{ r.columnOrder }}</td><td>{{ r.columnName }}</td><td>{{ r.nonUnique ? '중복 허용' : '고유' }}</td></tr></tbody></table></div><DiagnosticEvidence :evidence="indexEvidence" /><el-button @click="openPanel(latestPlan ? 'plan':'locks')">이전 진단으로 돌아가기</el-button>
            </div>
            <div v-else-if="panel==='logs'">
              <h3>{{ traceTarget }}의 요청 로그</h3><p>DB·서버 UUID·내부 스레드·세션과 연결 사용 시간 범위를 대조한 로그입니다. 같은 세션 번호만으로 연결하지 않습니다.</p>
              <div v-if="tracesLoaded && !traces.length" class="finding"><strong>{{ traceTarget.includes('트랜잭션') ? '차단 트랜잭션 식별 완료. COMMIT 지연 사유는 요청 로그 필요' : '연결된 요청 로그가 없습니다.' }}</strong><p>담당자에게 DB {{ db }}, 관측 #{{ observation.id }}, {{ traceTarget }}, 관측 시각 {{ time(observation.observedAt) }}를 전달하세요.</p></div>
              <article v-for="(trace,i) in traces" :key="i" class="finding"><h4>요청 {{ trace.requestId }}</h4><p>trace {{ trace.traceId || '없음' }} · 세션 {{ trace.sessionId }} · 내부 스레드 {{ trace.threadId }}</p><p>연결 사용 {{ time(trace.connectionAcquiredAt) }} → {{ time(trace.connectionReleasedAt) }}</p><ol class="request-timeline"><li v-for="(span,j) in trace.spans" :key="j"><div><strong>{{ span.name }}</strong><span>{{ number((new Date(span.endedAt).getTime()-new Date(span.startedAt).getTime())/1000) }}초</span></div><p>{{ time(span.startedAt) }} → {{ time(span.endedAt) }}</p><p>{{ span.detail }}</p></li></ol><p class="finding-note">DB 근거: 선택한 관측의 실행·잠금 관계. 애플리케이션 근거: 위 요청 로그의 각 구간. 겹치는 구간의 시간을 단순 합산하지 않습니다.</p><details><summary>원본 요청 로그 보기</summary><pre>{{ JSON.stringify(trace,null,2) }}</pre></details></article>
              <DiagnosticEvidence :evidence="observation.evidence.locks" />
            </div>
            <div v-else-if="panel==='compare' && baseline">
              <h3>같은 SQL·스키마의 완료 실행 비교</h3><p>기준 관측 {{ time(baseline.at) }} 이후, 위에서 선택한 시간 범위의 표본입니다. 같은 서버 시작 구간만 비교합니다. 서버 재시작 후에는 기준을 다시 선택하세요. 데이터량·부하가 같은지는 별도로 확인하세요.</p><div class="table-scroll"><table><thead><tr><th>구분</th><th>SQL 소요</th><th>SQL 잠금 통계*</th><th>검사 행</th></tr></thead><tbody><tr><td>개선 전 기준</td><td>{{ number(baseline.row.seconds) }}초</td><td>{{ number(baseline.row.lockSeconds) }}초</td><td>{{ number(baseline.row.rowsExamined) }}</td></tr><tr v-for="(r,i) in compareRows" :key="i"><td>{{ time(r.at) }}</td><td>{{ number(r.seconds) }}초</td><td>{{ number(r.lockSeconds) }}초</td><td>{{ number(r.rowsExamined) }}</td></tr></tbody></table></div><p>* Performance Schema LOCK_TIME이며 InnoDB 행 잠금 대기 시간 전체와 같지 않습니다.</p><p v-if="!compareRows.length">같은 조건의 이후 완료 실행을 아직 수집하지 않았습니다. 개선 후 관측을 저장하고 조회 범위를 넓히세요.</p>
            </div>
          </template>
          <div v-else class="empty-state"><h2>실행 한 건을 선택하세요</h2><p>세션 번호를 옮겨 적을 필요 없이 다음 진단에 자동으로 전달합니다.</p></div>
        </section>
      </div>
    </template>
  </div>
</template>

<style scoped>
.investigation { display:grid; gap:20px; min-width:0; }
.investigation-heading { display:flex; align-items:center; justify-content:space-between; gap:16px; flex-wrap:wrap; }
h1 { font-size:26px; margin:12px 0 6px; letter-spacing:-.6px; } h2 { font-size:18px; margin:0 0 12px; } h3 { font-size:16px; } h4 { font-size:15px; margin-bottom:8px; }
p { line-height:1.65; } .muted, .investigation-heading p { color:var(--muted); font-size:12px; }
.investigation-card { background:var(--surface); border:1px solid var(--line); border-radius:var(--radius); padding:22px; min-width:0; }
.scope-grid { display:grid; grid-template-columns:repeat(3,minmax(0,1fr)); gap:16px; align-items:end; }
label { display:grid; gap:6px; font-size:12px; font-weight:600; min-width:0; } input,select { width:100%; min-width:0; background:white; color:var(--text); border:1px solid #aaa; border-radius:4px; padding:8px; min-height:36px; }
.context-bar { display:flex; align-items:center; flex-wrap:wrap; gap:12px 24px; border-inline-start:3px solid var(--accent); padding:12px 16px; background:var(--subtle); font-size:12px; }
.investigation-columns { display:grid; grid-template-columns:minmax(240px, .8fr) minmax(0,2fr); gap:20px; align-items:start; }
.execution-options { display:grid; gap:8px; max-height:680px; overflow:auto; padding:3px; }
.execution-option { display:grid; gap:6px; text-align:start; background:white; border:1px solid var(--line); border-radius:4px; padding:14px; cursor:pointer; width:100%; }
.execution-option.active { border-color:var(--accent); box-shadow:inset 3px 0 var(--accent); background:var(--canvas); }
.execution-option code { font-size:12px; overflow-wrap:anywhere; max-height:72px; overflow:auto; }
.collection-details { margin-top:20px; } summary { cursor:pointer; font-weight:600; } details { margin-block:16px; }
.metric-grid { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:16px; } .metric-grid div { display:grid; gap:6px; } .metric-grid span { font-size:12px; color:var(--muted); } .metric-grid strong { font-size:17px; } .metric-grid div:last-child { grid-column:1/-1; }
pre { white-space:pre-wrap; overflow-wrap:anywhere; font-size:12px; } .selected-sql { padding:16px; background:var(--canvas); border:1px solid var(--line); }
.diagnosis-nav { display:flex; flex-wrap:wrap; gap:8px; padding-block:12px; border-block:1px solid var(--line); margin-block:20px; }
.diagnosis-nav button { background:white; border:1px solid var(--line); padding:8px 12px; border-radius:4px; cursor:pointer; } .diagnosis-nav [aria-current] { background:var(--accent); color:white; }
.finding { border:1px solid var(--line); padding:18px; margin-block:16px; border-radius:4px; } .finding p { margin-block:8px 12px; } .finding-note { background:var(--canvas); border-inline-start:3px solid var(--warning); padding:12px; }
.action-row { display:flex; flex-wrap:wrap; gap:12px; margin-block:16px; } .el-button { margin:0; white-space:normal; height:auto; min-height:34px; line-height:1.4; padding:8px 12px; max-width:100%; }
.lock-pair { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:16px; } .lock-pair>div { background:var(--canvas); padding:14px; } .lock-pair h3 { font-size:26px; margin:6px 0; } .lock-pair span { color:var(--muted); }
.sql-history, .request-timeline { padding-inline-start:20px; } .sql-history li, .request-timeline li { margin-block:14px; } .sql-history span { font-size:12px; color:var(--muted); } .request-timeline li { padding-inline-start:8px; } .request-timeline li>div { display:flex; justify-content:space-between; gap:12px; }
.table-scroll { overflow:auto; } table { width:100%; border-collapse:collapse; font-size:12px; } th,td { padding:12px; border-bottom:1px solid var(--line); text-align:start; } th { background:var(--canvas); white-space:nowrap; } .text-link { border:0; background:none; text-decoration:underline; cursor:pointer; text-align:start; color:var(--text); }
.empty-state { padding-block:40px; } button:disabled { cursor:not-allowed; opacity:.6; } :focus-visible { outline:2px solid var(--accent); outline-offset:3px; }
@media(max-width:1100px) { .investigation-columns { grid-template-columns:minmax(0,1fr); } .execution-options { max-height:280px; grid-template-columns:repeat(2,minmax(0,1fr)); } }
@media(max-width:650px) { .scope-grid,.metric-grid,.lock-pair,.execution-options { grid-template-columns:minmax(0,1fr); } .investigation-card { padding:14px; } h1 { font-size:22px; } .metric-grid div:last-child { grid-column:auto; } }
</style>
