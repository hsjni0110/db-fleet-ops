<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { getApiErrorMessage, getDatabaseInstance } from '../api';
import { createRecovery, getRecovery, getRecoveryCatalog, getRecoveries, previewRecovery, recoveryAction } from '../api/recoveryApi';
import type { RecoveryCatalog, RecoveryPlan, RecoveryPurpose, RecoveryRun } from '../api/recoveryApi';
const props=withDefaults(defineProps<{ verificationOnly?: boolean }>(), { verificationOnly: false });
const route=useRoute(), router=useRouter();
const db=Number(route.params.databaseId);
const name=ref('데이터베이스'), catalog=ref<RecoveryCatalog|null>(null), plan=ref<RecoveryPlan|null>(null), run=ref<RecoveryRun|null>(null);
const history=ref<RecoveryRun[]>([]), purpose=ref<RecoveryPurpose>('INSPECT'), incidentAt=ref(''), excluded=ref<string[]>([]);
const busy=ref(false), loading=ref(true), error=ref(''), confirmed=ref(false), reviewing=ref(false);
const choices: Array<{value: RecoveryPurpose; title: string; description: string}>=[
  {value:'INSPECT',title:'오류 이전 데이터 확인',description:'별도 DB에 복구. 원본 DB 변경 없음.'},
  {value:'CORRECT_CURRENT',title:'현재 DB의 오류 수정',description:'현재 DB의 잘못된 값 수정. 미지원.'},
  {value:'RESUME_SERVICE',title:'새 DB로 서비스 재개',description:'복구한 DB로 서비스 연결 변경. 연결 변경 미지원.'},
];
const running=computed(()=>!!run.value && ['RESTORING','REPLAYING','VERIFYING','APPROVING'].includes(run.value.status));
const step=computed(()=>props.verificationOnly?2:reviewing.value || !run.value || run.value.status==='PLANNED'?0:running.value?1:2);
const visiblePlan=computed(()=>reviewing.value || !run.value?plan.value:JSON.parse(run.value.planJson) as RecoveryPlan);
const progress=computed(()=>run.value?.status==='RESTORING'?0:run.value?.status==='REPLAYING'?1:2);
const success=computed(()=>['PASSED','APPROVED'].includes(run.value?.status??''));
const time=(value?: string)=>value?new Date(value).toLocaleString('ko-KR',{year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',second:'2-digit',hour12:false,fractionalSecondDigits:3}):'확인되지 않음';
const purposeName=(value: string)=>choices.find(c=>c.value===value)?.title??value;
const stateName=(value: string)=>({PLANNED:'계획 확인',RESTORING:'백업 복원 중',REPLAYING:'binlog 재생 중',APPROVING:'전환 승인 검증 중',VERIFYING:'데이터 검증 중',PASSED:'검증 통과',APPROVED:'전환 승인됨',DATA_FAILED:'데이터 불일치',CHECK_ERROR:'검증 실행 오류',EXECUTION_FAILED:'복구 실행 중단',STALE:'이전 검증 무효'}[value]??value);
let timer: ReturnType<typeof setTimeout>|undefined;
let disposed=false;
function schedule() { clearTimeout(timer); if(running.value && !disposed) timer=setTimeout(poll,2000); }
async function poll() {
  if(!run.value) return;
  try { run.value=await getRecovery(db,run.value.id); error.value=''; }
  catch(e) { error.value='상태 조회 실패: '+getApiErrorMessage(e); }
  schedule();
}
async function action(fn:()=>Promise<void>) { busy.value=true; error.value=''; try { await fn(); } catch(e) {error.value=getApiErrorMessage(e);} finally {busy.value=false;schedule();} }
function input() { return {purpose:purpose.value,incidentAt:new Date(incidentAt.value).toISOString(),requestId:'',excludedTransactions:excluded.value}; }
async function preview() {
  if(!incidentAt.value) {error.value='복구 시각 필수';return;}
  await action(async()=>{plan.value=await previewRecovery(db,input());confirmed.value=false;history.value=await getRecoveries(db);});
}
async function execute() {
  if(!plan.value || !confirmed.value) return;
  await action(async()=>{
    run.value=await createRecovery(db,{...input(),approvalToken:plan.value!.approvalToken});
    reviewing.value=false;
    await router.replace({query:{run:run.value.id}});
    run.value=await recoveryAction(db,run.value.id,'execute');
  });
}
async function invoke(command:string) { await action(async()=>{run.value=await recoveryAction(db,run.value!.id,command);}); }
async function openRun(id:number) { await action(async()=>{run.value=await getRecovery(db,id);reviewing.value=false;if(run.value.status==='PLANNED') revise();await router.replace({query:{run:id}});}); }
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
onMounted(async()=>{
  await action(async()=>{
    if (props.verificationOnly) {
      const [database, result] = await Promise.all([getDatabaseInstance(db), getRecovery(db, Number(route.params.runId))]);
      name.value = database.name; run.value = result;
      return;
    }
    const [database,previous]=await Promise.all([getDatabaseInstance(db),getRecoveries(db)]);
    name.value=database.name;history.value=previous;
    if(route.query.run) {run.value=await getRecovery(db,Number(route.query.run));if(run.value.status==='PLANNED' || route.query.edit==='1') revise();}
  });loading.value=false;
  if (!props.verificationOnly) {
    try { catalog.value=await getRecoveryCatalog(db);
      if (!incidentAt.value && catalog.value.rangeTo) {const date=new Date(catalog.value.rangeTo);incidentAt.value=new Date(date.getTime()-date.getTimezoneOffset()*60000).toISOString().slice(0,23);}
    }
    catch(e) { catalog.value={available:false,message:getApiErrorMessage(e)}; }
  }
});
onUnmounted(()=>{disposed=true;clearTimeout(timer);});
</script>

<template>
  <section class="page-stack recovery-page" v-loading="loading">
    <div class="card-header">
      <RouterLink :to="verificationOnly ? { path: '/verifications/recovery', query: { databaseId: db } } : '/jobs'">← {{ verificationOnly ? '복구 검증' : '운영 작업' }}</RouterLink>
      <RouterLink v-if="verificationOnly && run" :to="{ path: `/jobs/recovery/${db}`, query: { run: run.id } }">복구 작업</RouterLink>
      <RouterLink v-else-if="run && !running" :to="`/verifications/recovery/${db}/${run.id}`">복구 검증</RouterLink>
    </div>
    <header><h2>{{name}} {{ verificationOnly ? '복구 검증' : '복구' }}</h2></header>
    <el-steps v-if="!verificationOnly" :active="step" finish-status="success" simple aria-label="복구 단계">
      <el-step title="1. 복구 계획"/><el-step title="2. 복구 실행"/><el-step title="3. 검증 결과"/>
    </el-steps>
    <el-alert v-if="error" type="error" :title="error.replaceAll(' · ', '. ')" :closable="false" show-icon role="alert"/>
    <template v-if="step===0">
      <el-card shadow="never">
        <h3>복구 목적 선택</h3>
        <fieldset class="purpose-options" :disabled="busy"><legend class="sr-only">복구 목적</legend>
          <label v-for="choice in choices" :key="choice.value" :class="['purpose-option',{selected:purpose===choice.value}]">
            <input type="radio" v-model="purpose" :value="choice.value" :disabled="choice.value!=='INSPECT' || !catalog?.supportedPurposes?.includes(choice.value)" name="recovery-purpose"/>
            <span><strong>{{choice.title}}</strong><small>{{choice.description}}</small></span>
          </label>
        </fieldset>
        <details class="recovery-example" open>
          <summary>복구 예시</summary>
          <p>설명용 예시. 실제 DB 기록과 무관.</p>
          <table>
            <thead><tr><th>시각</th><th>변경 내용</th><th>13:59:59까지 복구 시</th></tr></thead>
            <tbody>
              <tr><td>13:50</td><td>정상 변경: 주문 101 결제 금액 30,000원</td><td>포함</td></tr>
              <tr><td>14:00</td><td>오류 변경: 주문 101 결제 금액 0원으로 변경</td><td>미포함</td></tr>
              <tr><td>14:05</td><td>정상 변경: 주문 102 신규 접수</td><td>미포함</td></tr>
            </tbody>
          </table>
          <p><strong>복구 결과: 주문 101 결제 금액 30,000원. 주문 102 없음.</strong></p>
          <p>주문 102 보존 시 오류 트랜잭션 제외 및 후속 거래 의존성 확인 필요.</p>
        </details>
        <div v-if="catalog?.available" class="backup-summary">
          <strong>{{catalog.backup?.label}} ({{catalog.backup?.verification}})</strong>
          <p>복구 가능 구간: {{time(catalog.rangeFrom)}} ~ {{time(catalog.rangeTo)}}</p>

        </div>
        <el-alert v-else-if="catalog" type="warning" :title="catalog.message.replaceAll(' · ', '. ')" :closable="false" show-icon/>
        <el-form label-position="top" @submit.prevent="preview" class="incident-form">
          <el-form-item label="복구 시각 (현재 시간대)"><input aria-label="복구 시각" class="native-input" type="datetime-local" step="0.001" v-model="incidentAt" :disabled="busy" required/></el-form-item>
          <el-button native-type="submit" :loading="busy" :disabled="!catalog?.available">계획 생성</el-button>
        </el-form>
      </el-card>
      <el-card v-if="plan" shadow="never">
        <h3>복구 후 검증 기준</h3>
        <p>복구 시각: {{time(plan.incidentAt)}}</p>
        <el-alert v-for="blocker in plan.blockers" :key="blocker" :title="blocker.replaceAll(' · ', '. ')" type="warning" :closable="false" show-icon/>
        <el-table :data="Object.entries(plan.expectations).map(([key,value])=>({key,value}))">
          <el-table-column label="검증 항목"><template #default="{row}">{{row.key==='technical'?'테이블 무결성':row.key.startsWith('rows:')?`${row.key.slice(5)} 행 수`:row.key}}</template></el-table-column>
          <el-table-column prop="value" label="기대값"/>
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
      <el-card v-if="history.length && !reviewing" shadow="never"><h3>복구 이력</h3><div v-for="item in history" :key="item.id" class="history-row"><span>{{time(item.createdAt)}} — {{purposeName(item.purpose)}} ({{stateName(item.status)}})</span><el-button text @click="openRun(item.id)">상세</el-button></div></el-card>
    </template>
    <el-card v-else-if="step===1" shadow="never" aria-live="polite">
      <h3>복구 진행</h3>
      <el-steps :active="progress" direction="vertical" :space="85" finish-status="success"><el-step title="백업 복원 중" description="백업 → 복구 인스턴스"/><el-step title="binlog 재생 중" description="계획 기준 트랜잭션 재생"/><el-step title="데이터 검증 중" description="복구 인스턴스 정합성 검사"/></el-steps>

    </el-card>
    <el-card v-else-if="run" shadow="never">
      <el-alert :title="run.summary.replaceAll(' · ', '. ')" :type="success?'success':running?'info':'error'" :closable="false" show-icon role="status"/>
      <h3>{{stateName(run.status)}}</h3><p>{{purposeName(run.purpose)}}</p>
      <el-table v-if="run.results.length" :data="run.results">
        <el-table-column prop="label" label="검증 항목" min-width="150"/><el-table-column label="기대값"><template #default="{row}">{{row.checkKey==='business'?`${row.expectedValue}건`:row.expectedValue}}</template></el-table-column><el-table-column label="실제값"><template #default="{row}">{{row.actualValue===null?'미실행':row.checkKey==='business'?`${row.actualValue}건`:row.actualValue}}</template></el-table-column>
        <el-table-column label="결과"><template #default="{row}">{{row.status==='PASSED'?'통과':row.status==='FAILED'?'데이터 불일치':'검증 실행 오류'}}</template></el-table-column>
      </el-table>
      <div class="recovery-actions">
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
        <el-button v-else-if="run.status==='PLANNED'" type="primary" :loading="busy" @click="invoke('execute')">복구 실행</el-button>
        </template>
      </div>
      <p v-if="run.status==='EXECUTION_FAILED'">재시도 정책: 신규 인스턴스 백업 복원</p>
      <p v-if="!success">전환 차단: 필수 검증 미통과</p>
      <p v-if="run.purpose==='RESUME_SERVICE'">서비스 연결 변경 미지원</p>

      <details class="evidence"><summary>복구 명세</summary><p>복구 인스턴스: {{run.candidateId}} / {{visiblePlan?.schema}}</p><p>백업: {{visiblePlan?.backup.label}}</p></details>
    </el-card>
  </section>
</template>
<style scoped>
.recovery-page{max-width:1100px;margin:0 auto;width:100%}.recovery-page h2{margin:0}.recovery-page h3{margin:0 0 16px}.recovery-page p{color:var(--el-text-color-regular);line-height:1.65}.purpose-options{border:0;padding:0;display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:12px;margin:20px 0}.purpose-option{display:flex;align-items:flex-start;gap:10px;border:1px solid var(--el-border-color);border-radius:8px;padding:16px;cursor:pointer}.purpose-option.selected{border-color:var(--el-color-primary);background:var(--el-color-primary-light-9)}.purpose-option small{display:block;margin-top:8px;line-height:1.6;color:var(--el-text-color-regular)}.recovery-example{margin:20px 0}.recovery-example summary{cursor:pointer;font-weight:600}.recovery-example table{width:100%;border-collapse:collapse;text-align:left}.recovery-example th,.recovery-example td{padding:10px;border-bottom:1px solid var(--el-border-color-lighter)}.purpose-option input{margin-top:4px}.backup-summary,.next-action{background:var(--el-fill-color-light);padding:18px;border-radius:8px;margin:20px 0}.backup-summary p{margin:6px 0}.incident-form{display:flex;gap:16px;align-items:center;flex-wrap:wrap;margin-top:24px}.native-input{font:inherit;border:1px solid var(--el-border-color);border-radius:4px;padding:7px 10px;color:var(--el-text-color-primary);background:var(--el-bg-color)}.evidence{margin-top:24px}.evidence summary{cursor:pointer;color:var(--el-color-primary)}.recovery-actions{margin-top:24px}.transaction-title{margin-top:24px!important}.el-alert+h3{margin-top:20px}.history-row{display:flex;justify-content:space-between;align-items:center;gap:16px;padding:12px 0;border-bottom:1px solid var(--el-border-color-lighter)}.sr-only{position:absolute;width:1px;height:1px;overflow:hidden;clip:rect(0,0,0,0)}@media(max-width:760px){.purpose-options{grid-template-columns:1fr}.history-row{align-items:flex-start;flex-direction:column}.incident-form{display:block}.recovery-page :deep(.el-step__title){font-size:13px}.recovery-page :deep(.el-checkbox){white-space:normal;height:auto}}
</style>
