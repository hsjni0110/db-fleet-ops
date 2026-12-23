<script setup lang="ts">
import { ElMessageBox } from 'element-plus';
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import RecoveryRuleEditor from '../components/RecoveryRuleEditor.vue';
import { getApiErrorMessage, getDatabaseInstance } from '../api';
import { createRecovery, getRecovery, startRecoveryCatalogPreparation, previewRecovery, recoveryAction, switchRecovery } from '../api/recoveryApi';
import type { RecoveryAction, RecoveryCatalog, RecoveryPlan, RecoveryPlanRequest, RecoveryPurpose, RecoveryRun } from '../api/recoveryApi';
const props=withDefaults(defineProps<{ verificationOnly?: boolean }>(), { verificationOnly: false });
const route=useRoute(), router=useRouter();
const db=Number(route.params.databaseId);
const name=ref('데이터베이스'), catalog=ref<RecoveryCatalog|null>(null), plan=ref<RecoveryPlan|null>(null), run=ref<RecoveryRun|null>(null);
const purpose=ref<RecoveryPurpose>('INSPECT'), incidentAt=ref(''), excluded=ref<string[]>([]);
const rulesDirty=ref(false);
function rulesChanged() { plan.value=null; confirmed.value=false; }
const busy=ref(false), loading=ref(true), error=ref(''), confirmed=ref(false), reviewing=ref(false);
const excludedAccepted = ref(false), reprocessingAccepted = ref(false);
const transitionJob = ref<number>();
const choices: Array<{value: RecoveryPurpose; title: string; description: string}>=[
  {value:'INSPECT',title:'오류 이전 데이터 확인',description:'별도 DB에 복구. 원본 DB 변경 없음.'},
  {value:'CORRECT_CURRENT',title:'현재 DB의 오류 수정',description:'현재 DB의 잘못된 값 수정. 미지원.'},
  {value:'RESUME_SERVICE',title:'새 DB로 서비스 재개',description:'검증·승인한 관리형 복구본으로 서비스 연결을 전환합니다.'},
];
const running=computed(()=>!!run.value && ['RESTORING','REPLAYING','VERIFYING','APPROVING'].includes(run.value.status));
const step=computed(()=>props.verificationOnly?2:reviewing.value || !run.value || run.value.status==='PLANNED'?0:running.value?1:2);
const visiblePlan=computed(()=>reviewing.value || !run.value?plan.value:JSON.parse(run.value.planJson) as RecoveryPlan);
const verificationMethod=(key: string)=>key.startsWith('rows:')?'SELECT COUNT(*)':key==='technical'?'CHECK TABLE':key.startsWith('rule:')?'등록 SQL':'계획 기준 비교';
const progress=computed(()=>run.value?.status==='RESTORING'?0:run.value?.status==='REPLAYING'?1:2);
const success=computed(()=>['PASSED','APPROVED','SWITCHED'].includes(run.value?.status??''));
const time=(value?: string)=>value?new Date(value).toLocaleString('ko-KR',{year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false,fractionalSecondDigits:3}):'확인되지 않음';
const purposeName=(value: string)=>choices.find(c=>c.value===value)?.title??value;
const timezone=Intl.DateTimeFormat().resolvedOptions().timeZone;
const checkValue=(key: string,value: unknown)=>value===null || value===undefined?'미실행':key.startsWith('rows:')?`${value}행`:key.startsWith('rule:') || key==='business'?`${value}건`:String(value);

let timer: ReturnType<typeof setTimeout>|undefined;
let disposed=false;
const pageController = new AbortController();
const RECOVERY_POLL_INTERVAL_MS = 2000;
function schedule() { clearTimeout(timer); if(running.value && !disposed) timer=setTimeout(poll,RECOVERY_POLL_INTERVAL_MS); }
async function poll() {
  if (!run.value || disposed) return;
  try {
    const result = await getRecovery(db, run.value.id, pageController.signal);
    if (disposed) return;
    run.value = result;
    error.value = '';
  } catch (cause) {
    if (!disposed) error.value = '상태 조회 실패: ' + getApiErrorMessage(cause);
  }
  schedule();
}
async function action(work: () => Promise<void>) {
  if (disposed) return;
  busy.value = true;
  error.value = '';
  try { await work(); }
  catch (cause) { if (!disposed) error.value = getApiErrorMessage(cause); }
  finally { if (!disposed) { busy.value = false; schedule(); } }
}
function input(): RecoveryPlanRequest {
  return { purpose: purpose.value, incidentAt: new Date(incidentAt.value).toISOString(), requestId: '', excludedTransactions: excluded.value };
}
async function preview() {
  if (!incidentAt.value) { error.value = '복구 시각 필수'; return; }
  await action(async () => {
    const result = await previewRecovery(db, input(), { signal: pageController.signal });
    if (disposed) return;
    plan.value = result;
    confirmed.value = false;
  });
}
async function execute() {
  if (!plan.value || !confirmed.value) return;
  await action(async () => {
    const created = await createRecovery(db, { ...input(), approvalToken: plan.value!.approvalToken }, pageController.signal);
    if (disposed) return;
    run.value = created;
    reviewing.value = false;
    await router.replace({ query: { run: created.id } });
    if (disposed) return;
    const result = await recoveryAction(db, created.id, 'execute', pageController.signal);
    if (!disposed) run.value = result;
  });
}
async function invoke(command: RecoveryAction) {
  await action(async () => {
    const result = await recoveryAction(db, run.value!.id, command, pageController.signal);
    if (!disposed) run.value = result;
  });
}
async function requestCutover() {
  if (!run.value || !excludedAccepted.value || !reprocessingAccepted.value) return;
  await action(async () => {
    const current = run.value!;
    const key = `pitr-cutover:${db}:${current.id}:${current.approvedAt}`;
    const requestId = sessionStorage.getItem(key) ?? crypto.randomUUID();
    sessionStorage.setItem(key, requestId);
    const result = await switchRecovery(db, current.id, {
      requestId, excludedData: excludedAccepted.value, reprocessing: reprocessingAccepted.value,
    });
    transitionJob.value = result.jobId;
  });
}
async function releaseArtifacts() {
  try { await ElMessageBox.confirm('백업 참조를 해제하면 이 계획으로 재복구·재검증할 수 없습니다. 복구본과 결과 이력은 유지합니다.', '복구 참조 해제', {confirmButtonText:'참조 해제',cancelButtonText:'취소',type:'warning'}); } catch { return; }
  await invoke('release-artifacts');
}
function toggleExclusion(id:string) { excluded.value=excluded.value.includes(id)?excluded.value.filter(v=>v!==id):[...excluded.value,id];confirmed.value=false; }
function revise() {
  const prior=visiblePlan.value;
  if(prior) {purpose.value=prior.purpose; excluded.value=prior.excludedTransactions??[]; const date=new Date(prior.incidentAt);incidentAt.value=new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,23);}
  reviewing.value=true; plan.value=null; confirmed.value=false;
}
function deliver() {
  if(!run.value || !success.value) return;
  const content=JSON.stringify({database:name.value,purpose:purposeName(run.value.purpose),candidateId:run.value.candidateId,plan:visiblePlan.value,results:run.value.results},null,2);
  const url=URL.createObjectURL(new Blob([content],{type:'application/json'})); const a=document.createElement('a'); a.href=url;a.download=`recovery-${run.value.id}.json`;a.click();URL.revokeObjectURL(url);
}
watch([purpose,incidentAt],()=>{plan.value=null;confirmed.value=false;});
watch(() => `${run.value?.id}:${run.value?.approvedAt}`, () => {
  excludedAccepted.value = false;
  reprocessingAccepted.value = false;
  transitionJob.value = undefined;
});
onMounted(async () => {
  await action(async () => {
    if (props.verificationOnly) {
      const [database, result] = await Promise.all([
        getDatabaseInstance(db), getRecovery(db, Number(route.params.runId), pageController.signal),
      ]);
      if (disposed) return;
      name.value = database.name;
      run.value = result;
      return;
    }
    const database = await getDatabaseInstance(db);
    if (disposed) return;
    name.value = database.name;
    if (route.query.run) {
      const result = await getRecovery(db, Number(route.query.run), pageController.signal);
      if (disposed) return;
      run.value = result;
      if (result.status === 'PLANNED' || route.query.edit === '1') revise();
    }
  });
  if (disposed) return;
  loading.value = false;
  if (!props.verificationOnly) {
    try {
      const result = await startRecoveryCatalogPreparation(db, { signal: pageController.signal });
      if (disposed) return;
      catalog.value = result;
      if (!incidentAt.value && result.rangeTo) {
        const date = new Date(result.rangeTo);
        incidentAt.value = new Date(date.getTime() - date.getTimezoneOffset() * 60000).toISOString().slice(0, 23);
      }
    } catch (cause) {
      if (!disposed) catalog.value = { available: false, message: getApiErrorMessage(cause) };
    }
  }
});
onUnmounted(() => {
  disposed = true;
  pageController.abort();
  clearTimeout(timer);
});
</script>

<template>
  <section class="page-stack recovery-page" v-loading="loading">
    <div class="card-header">
      <RouterLink :to="verificationOnly ? { path: '/verifications/recovery', query: { databaseId: db } } : '/jobs'">← {{ verificationOnly ? '복구 검증' : '운영 작업' }}</RouterLink>
      <RouterLink v-if="verificationOnly && run" :to="{ path: `/jobs/recovery/${db}`, query: { run: run.id } }">복구 작업</RouterLink>
      <RouterLink v-else-if="run && !running" :to="`/verifications/recovery/${db}/${run.id}`">복구 검증</RouterLink>
    </div>
    <nav aria-label="복구 출처"><RouterLink :to="`/databases/${db}`">DB #{{ db }} · 원본과 백업 출처</RouterLink></nav>
    <header><h2>{{name}} {{ verificationOnly ? '복구 검증' : '복구' }}</h2></header>
    <el-steps v-if="!verificationOnly" :active="step" finish-status="success" simple aria-label="복구 단계">
      <el-step title="1. 복구 계획"/><el-step title="2. 복구 실행"/><el-step title="3. 검증 결과"/>
    </el-steps>
    <el-alert v-if="error" type="error" :title="error.replaceAll(' · ', '. ')" :closable="false" show-icon role="alert"/>
    <template v-if="step===0">
      <el-card shadow="never">
        <h3>오류 이전 데이터 확인</h3>
        <p>지정 시각까지 별도 DB에 복구. 원본 DB 변경 없음.</p>
        <aside class="recovery-example" aria-label="복구 예시">
          <strong>예시: 14:00 오류 발생 → 13:59:59 복구</strong>
          <p>오류 이전 값 보존. 14:05 신규 주문 미포함.</p>
        </aside>
        <p v-if="!catalog" role="status">백업 및 복구 가능 구간 조회 중</p>
        <div v-if="catalog?.available" class="backup-summary">
          <strong>{{catalog.backup?.label}} ({{catalog.backup?.verification}})</strong>
          <p>최근 백업의 복구 가능 구간: {{time(catalog.rangeFrom)}} ~ {{time(catalog.rangeTo)}}</p>

        </div>
        <el-alert v-else-if="catalog" type="warning" :title="catalog.message.replaceAll(' · ', '. ')" :closable="false" show-icon/>
        <RecoveryRuleEditor :database-id="db" :disabled="busy" @saved="rulesChanged" @dirty="rulesDirty=$event; rulesChanged()"/>
        <el-form label-position="top" @submit.prevent="preview" class="incident-form">
          <el-form-item :label="`복구 시각 (${timezone})`"><input aria-label="복구 시각" class="native-input" type="datetime-local" step="0.001" v-model="incidentAt" :disabled="busy" required/></el-form-item>
          <el-button native-type="submit" :loading="busy" :type="plan ? 'default' : 'primary'" :disabled="!catalog?.available || rulesDirty">계획 확인</el-button>
        </el-form>
      </el-card>
      <el-card v-if="plan" shadow="never">
        <h3>복구 계획</h3>
        <p>복구 시각: {{time(plan.incidentAt)}}</p>
        <el-alert v-for="blocker in plan.blockers" :key="blocker" :title="blocker.replaceAll(' · ', '. ')" type="warning" :closable="false" show-icon/>
        <el-table :data="Object.entries(plan.expectations).map(([key,value])=>({key,value}))">
          <el-table-column label="검증 항목"><template #default="{row}">{{row.key==='technical'?'테이블 무결성':row.key.startsWith('rows:')?`${row.key.slice(5)} 행 수`:plan.backupSource?.rules?.find(rule=>`rule:${rule.code}`===row.key)?.name ?? row.key}}</template></el-table-column>
          <el-table-column label="기대값"><template #default="{row}">{{checkValue(row.key,row.value)}}</template></el-table-column>
        </el-table>
        <h3 class="transaction-title">백업 이후 변경 내역</h3>
        <el-table v-if="plan.transactions.length" :data="plan.transactions">
          <el-table-column label="제외" width="70"><template #default="{row}"><input type="checkbox" :aria-label="`${row.id} 제외`" :checked="excluded.includes(row.id)" :disabled="busy" @change="toggleExclusion(row.id)"/></template></el-table-column>
          <el-table-column prop="tables" label="테이블"/><el-table-column prop="changes" label="변경 행"/>
          <el-table-column label="COMMIT 시각"><template #default="{row}">{{time(row.at)}}</template></el-table-column>
          <el-table-column label="복구 시 적용 여부" min-width="190"><template #default="{row}">{{row.kind==='INCLUDED'?'적용':new Date(row.at)>new Date(plan.incidentAt)?'미적용 (복구 시각 이후)':'미적용 (직접 제외)'}}</template></el-table-column>
        </el-table>
        <p v-else>백업 이후 적용할 변경 없음</p>
        <el-button v-if="JSON.stringify(excluded)!==JSON.stringify(plan.excludedTransactions)" :loading="busy" @click="preview">제외 조건 적용</el-button>
        <details class="evidence"><summary>binlog 상세</summary><p>연속성: {{plan.continuity?'정상':'확인 필요'}} / {{plan.logFile}}</p><p v-for="row in plan.transactions" :key="row.id">{{row.id}} / position {{row.start}} ~ {{row.end}}</p></details>

        <el-checkbox v-model="confirmed" :disabled="busy || !!plan.blockers.length || JSON.stringify(excluded)!==JSON.stringify(plan.excludedTransactions)">적용할 변경과 검증 기준 확인</el-checkbox>
        <div class="recovery-actions"><el-button type="primary" :disabled="!confirmed || !!plan.blockers.length || JSON.stringify(excluded)!==JSON.stringify(plan.excludedTransactions)" :loading="busy" @click="execute">복구 실행</el-button></div>
      </el-card>

    </template>
    <el-card v-else-if="step===1" shadow="never" aria-live="polite">
      <h3>복구 진행</h3>
      <el-steps :active="progress" direction="vertical" :space="85" finish-status="success"><el-step title="백업 복원 중"/><el-step title="binlog 재생 중"/><el-step title="데이터 검증 중"/></el-steps>

    </el-card>
    <el-card v-else-if="run" shadow="never">
      <el-alert :title="run.summary.replaceAll(' · ', '. ')" :type="success?'success':running?'info':'error'" :closable="false" show-icon role="status"/>

      <p v-if="run.results.length">검사 대상: 복구 인스턴스의 {{visiblePlan?.schema}} 스키마</p>
      <table v-if="run.results.length" class="result-table" aria-label="복구 검증 결과">
        <thead><tr><th>검증 항목</th><th>검사 방법</th><th>기대값</th><th>실제값</th><th>결과</th></tr></thead>
        <tbody><tr v-for="result in run.results" :key="result.checkKey">
          <th scope="row">{{result.label}}</th>
          <td data-label="검사 방법">{{verificationMethod(result.checkKey)}}</td>
          <td data-label="기대값">{{checkValue(result.checkKey,result.expectedValue)}}</td>
          <td data-label="실제값">{{checkValue(result.checkKey,result.actualValue)}}</td>
          <td data-label="결과">{{result.status==='PASSED'?'통과':result.status==='FAILED'?'데이터 불일치':'검증 실행 오류'}}</td>
        </tr></tbody>
      </table>
      <p v-if="run.results.length && !visiblePlan?.backupSource?.rules?.length">업무 규칙 미등록. 행 수와 테이블 무결성만 검사.</p>
      <details v-if="visiblePlan?.backupSource?.rules?.length" class="evidence">
        <summary>검증 SQL 및 판정 기준</summary>
        <p>행 수 기준: 백업 행 수 + INSERT − DELETE. SQL 규칙: 위반 0건.</p>
        <div v-for="rule in visiblePlan.backupSource.rules" :key="rule.code"><strong>{{rule.name}}</strong><pre class="rule-sql">{{rule.query}}</pre></div>
      </details>
      <p v-for="result in run.results.filter(r=>r.status==='ERROR')" :key="result.checkKey">{{result.label}}: {{result.message.replaceAll(' · ', '. ')}}</p>
      <p v-if="run.artifactsReleased">백업 참조 해제 완료 · 다시 실행하려면 새 계획이 필요합니다.</p>
      <el-button v-if="!running && !run.artifactsReleased" :loading="busy" @click="releaseArtifacts">백업 참조 해제</el-button>
      <div v-if="!run.artifactsReleased" class="recovery-actions">
        <RouterLink v-if="run.status==='CHECK_ERROR'" :to="{path:`/jobs/recovery/${db}`,query:{run:run.id,edit:'1'}}" class="el-button">검증 규칙 수정</RouterLink>
        <template v-if="verificationOnly">
          <el-button v-if="run.status==='CHECK_ERROR'" type="primary" :loading="busy" @click="invoke('reverify')">재검증</el-button>
          <el-button v-else-if="success" type="primary" @click="deliver">검증 결과 내보내기</el-button>
          <RouterLink v-else :to="{ path: `/jobs/recovery/${db}`, query: { run: run.id, ...(['DATA_FAILED','STALE'].includes(run.status) ? { edit: '1' } : {}) } }" class="el-button el-button--primary">{{ ['DATA_FAILED','STALE'].includes(run.status) ? '복구 계획 수정' : '복구 작업' }}</RouterLink>
        </template>
        <template v-else>
        <el-button v-if="run.status==='CHECK_ERROR'" type="primary" :loading="busy" @click="invoke('reverify')">재검증</el-button>
        <el-button v-else-if="['DATA_FAILED','STALE'].includes(run.status)" type="primary" @click="revise">복구 계획 수정</el-button>
        <el-button v-else-if="run.status==='EXECUTION_FAILED'" type="primary" :loading="busy" @click="invoke('retry')">신규 인스턴스 복구</el-button>
        <el-button v-else-if="success && run.purpose==='INSPECT'" type="primary" @click="deliver">검증 결과 내보내기</el-button>
        <el-button v-else-if="run.status==='PASSED' && run.purpose==='RESUME_SERVICE'" type="primary" :loading="busy" @click="invoke('approve')">전환 승인</el-button>
        <el-button v-else-if="run.status==='APPROVED'" :loading="busy" @click="invoke('reverify')">승인 갱신을 위한 재검증</el-button>
        <el-button v-else-if="run.status==='PLANNED'" type="primary" :loading="busy" @click="invoke('execute')">복구 실행</el-button>
        </template>
      </div>
      <p v-if="run.status==='EXECUTION_FAILED'">재시도 정책: 신규 인스턴스 백업 복원</p>
      <p v-if="run.approvalExpiresAt">전환 승인 유효기한: {{ new Date(run.approvalExpiresAt).toLocaleString('ko-KR') }}. 만료 후에는 재검증과 재승인이 필요합니다.</p>
      <p v-if="!success && run.purpose==='RESUME_SERVICE'">전환 차단: 필수 검증 미통과</p>
      <div v-if="run.status==='APPROVED' && !verificationOnly && !run.artifactsReleased">
        <p>승인한 과거 상태로 전환합니다. 계획에서 제외한 트랜잭션은 다시 적용하지 않으며, 계획 이후 원본이 변경되면 전환을 중단합니다.</p>
        <el-checkbox v-model="excludedAccepted">계획의 제외 데이터 범위를 확인했습니다.</el-checkbox>
        <el-checkbox v-model="reprocessingAccepted">애플리케이션 재처리·중복 처리 영향을 확인했습니다.</el-checkbox>
        <el-button type="danger" :loading="busy" :disabled="!excludedAccepted || !reprocessingAccepted || !!transitionJob" @click="requestCutover">승인한 복구본으로 서비스 전환</el-button>
      </div>
      <RouterLink v-if="transitionJob" :to="`/jobs/${transitionJob}`">전환 Job #{{ transitionJob }} · 진행 결과 확인</RouterLink>
      <p v-if="run.status==='SWITCHED'">서비스 전환 완료 · 클러스터 화면에서 새 Primary의 백업·사본 복원 상태를 확인하세요.</p>

      <details class="evidence"><summary>복구 명세</summary><p>복구 인스턴스: {{run.candidateId}} / {{visiblePlan?.schema}}</p><p>백업: {{visiblePlan?.backup.label}}</p><p>적용 트랜잭션: {{visiblePlan?.transactions.filter(t=>t.kind==='INCLUDED').length ?? 0}}건</p><p v-if="run.candidateVersion">검증 결과 해시: <code class="fingerprint">{{run.candidateVersion}}</code></p><p v-if="run.candidateVersion">용도: 검증 이후 데이터 및 스키마 변경 감지. 원본 데이터와의 일치 판정에는 사용하지 않음.</p></details>
    </el-card>
  </section>
</template>
<style scoped>
.rule-sql{white-space:pre-wrap;overflow-wrap:anywhere;padding:12px;background:var(--el-fill-color-light)}.fingerprint{overflow-wrap:anywhere}.recovery-page{min-width:0;overflow-wrap:anywhere;max-width:1100px;margin:0 auto;width:100%}.recovery-page h2{margin:0}.recovery-page h3{margin:0 0 16px}.recovery-page p{color:var(--el-text-color-regular);line-height:1.65}.recovery-example{margin:16px 0;padding-left:12px;border-left:3px solid var(--el-border-color)}.recovery-example p{margin:4px 0}.backup-summary,.next-action{background:var(--el-fill-color-light);padding:18px;border-radius:8px;margin:20px 0}.backup-summary p{margin:6px 0}.incident-form{display:flex;gap:16px;align-items:center;flex-wrap:wrap;margin-top:24px}.native-input{box-sizing:border-box;max-width:100%;font:inherit;border:1px solid var(--el-border-color);border-radius:4px;padding:7px 10px;color:var(--el-text-color-primary);background:var(--el-bg-color)}.evidence{margin-top:24px}.evidence summary{cursor:pointer;color:var(--el-color-primary)}.recovery-actions{margin-top:24px}.transaction-title{margin-top:24px!important}.el-alert+h3{margin-top:20px}@media(max-width:760px){.incident-form{display:block}.recovery-page :deep(.el-step__title){font-size:13px}.recovery-page :deep(.el-checkbox){white-space:normal;height:auto}}
@media(max-width:480px){.recovery-page :deep(.el-steps--simple){flex-direction:column;align-items:flex-start;gap:12px;padding:16px}.recovery-page :deep(.el-step.is-simple .el-step__title){max-width:none;white-space:nowrap}.recovery-page :deep(.el-step.is-simple .el-step__arrow){display:none}}
.result-table{width:100%;border-collapse:collapse;text-align:start;font-size:14px;line-height:1.6}.result-table th,.result-table td{padding:12px;border-bottom:1px solid var(--el-border-color-lighter);overflow-wrap:anywhere}.result-table thead{background:var(--el-fill-color-light)}.result-table tbody th{font-weight:500}.result-table td{font-variant-numeric:tabular-nums}
@media(max-width:600px){.result-table thead{display:none}.result-table,.result-table tbody,.result-table tr,.result-table th,.result-table td{display:block}.result-table tr{padding:12px 0;border-bottom:1px solid var(--el-border-color)}.result-table th,.result-table td{border:0;padding:4px 0}.result-table tbody th{font-weight:600}.result-table td{display:grid;grid-template-columns:80px minmax(0,1fr);gap:8px}.result-table td::before{content:attr(data-label);color:var(--el-text-color-regular)}}
</style>
