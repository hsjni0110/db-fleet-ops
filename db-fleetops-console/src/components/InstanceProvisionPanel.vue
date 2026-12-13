<script setup lang="ts">
import { onMounted,onUnmounted,ref,reactive,computed } from 'vue';
import { ElMessageBox } from 'element-plus';
import { listManagedInstances,listProvisionHosts,listProvisionProfiles,storeServiceCredential,provisionInstance,retireInstance,setHostBudget } from '../api/instanceApi';
import type { ManagedInstance,ProvisionHost,ProvisionRequest } from '../api/instanceApi';
import { getApiErrorMessage } from '../api';
const props=defineProps<{databaseId?: number}>();
const emit=defineEmits<{changed: []}>();
const instances=ref<ManagedInstance[]>([]),hosts=ref<ProvisionHost[]>([]),profiles=ref<{id:string;image:string}[]>([]);
const rows=computed(()=>instances.value.filter(i=>!props.databaseId||i.databaseId===props.databaseId));
const error=ref(''),busy=ref(false),expanded=ref(false);
const form=reactive({hostId:'',profileId:'',databaseName:'',username:'',password:''});
const budget=reactive({cpu:0,memoryGiB:0,storageGiB:0});
let pending: ProvisionRequest | null=null;
let timer: ReturnType<typeof setInterval> | undefined;
function changedInput() {pending=null;}
function selectHost() {const h=hosts.value.find(h=>h.hostId===form.hostId);if(h){budget.cpu=h.cpuBudget;budget.memoryGiB=h.memoryBudgetBytes/2**30;budget.storageGiB=h.storageBudgetBytes/2**30;}changedInput();}
async function refresh() {try {instances.value=await listManagedInstances();}catch(e){error.value=getApiErrorMessage(e);}}
async function saveBudget() {busy.value=true;try{await setHostBudget(form.hostId,budget.cpu,budget.memoryGiB*2**30,budget.storageGiB*2**30);hosts.value=await listProvisionHosts();error.value='';}catch(e){error.value=getApiErrorMessage(e);}finally{busy.value=false;}}
async function create() {
  busy.value=true;error.value='';
  try {
    if(!pending){const credential=await storeServiceCredential(form.username,form.password);pending={requestId:crypto.randomUUID(),hostId:form.hostId,profileId:form.profileId,databaseName:form.databaseName,credentialRef:credential.credentialRef};}
    await provisionInstance(pending);pending=null;form.password='';expanded.value=false;await refresh();emit('changed');
  } catch(e){error.value=getApiErrorMessage(e);}finally{busy.value=false;}
}
async function retire(instance: ManagedInstance) {
  try {await ElMessageBox.confirm('이 DB의 접속을 중단하고 컨테이너를 제거합니다. 데이터 볼륨과 디스크 예약은 보존됩니다.','DB 정리',{type:'warning',confirmButtonText:'볼륨을 보존하고 정리',cancelButtonText:'취소'});}catch{return;}
  busy.value=true;try{await retireInstance(instance);await refresh();emit('changed');}catch(e){error.value=getApiErrorMessage(e);}finally{busy.value=false;}
}
onMounted(async()=>{await refresh();try{hosts.value=await listProvisionHosts();profiles.value=await listProvisionProfiles();form.profileId=profiles.value[0]?.id??'';}catch(e){error.value=getApiErrorMessage(e);}timer=setInterval(refresh,5000);});
onUnmounted(()=>{if(timer)clearInterval(timer);});
const labels:Record<string,string>={PROVISIONING:'구축 중',AVAILABLE:'초기 검증 완료',QUARANTINED:'확인 필요',BLOCKED:'실행 차단',RETIRING:'정리 중',STOPPED:'컨테이너 정리 완료'};
</script>
<template>
  <el-card shadow="never">
    <template #header><div class="card-header"><span>FleetOps 관리형 DB</span><el-button v-if="!databaseId" @click="expanded=!expanded">새 MySQL 구축</el-button></div></template>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <el-form v-if="expanded && !databaseId" label-position="top" @submit.prevent="create">
      <el-form-item label="호스트"><el-select v-model="form.hostId" placeholder="등록된 Docker 호스트" @change="selectHost"><el-option v-for="h in hosts" :key="h.hostId" :value="h.hostId" :label="`Agent #${h.agentId} · ${h.hostId}`" /></el-select></el-form-item>
      <p>추가 생성 예산입니다. 미설정이면 구축이 차단됩니다. DB 하나당 1 CPU · 메모리 1 GiB · 디스크 예약 10 GiB가 필요합니다.</p>
      <div class="budget-fields"><label>CPU <el-input-number v-model="budget.cpu" :min="0" /></label><label>메모리 GiB <el-input-number v-model="budget.memoryGiB" :min="0" /></label><label>디스크 GiB <el-input-number v-model="budget.storageGiB" :min="0" /></label><el-button :disabled="!form.hostId||busy" @click="saveBudget">예산 저장</el-button></div>
      <el-form-item label="검증된 프로필"><el-select v-model="form.profileId" @change="changedInput"><el-option v-for="p in profiles" :key="p.id" :value="p.id" :label="p.id" /></el-select></el-form-item>
      <el-form-item label="업무 스키마"><el-input v-model="form.databaseName" placeholder="orders" @input="changedInput" /></el-form-item>
      <el-form-item label="서비스 계정"><el-input v-model="form.username" placeholder="orders_app" autocomplete="off" @input="changedInput" /></el-form-item>
      <el-form-item label="서비스 비밀번호 (12~128자)"><el-input v-model="form.password" type="password" autocomplete="new-password" show-password @input="changedInput" /></el-form-item>
      <p>서비스 계정에는 해당 스키마의 조회·입력·수정·삭제만 허용합니다. 관리 계정은 자동 생성됩니다. 접속은 Mac 로컬 포트와 전용 Docker 네트워크로 제한합니다.</p>
      <el-button type="primary" native-type="submit" :loading="busy" :disabled="!form.hostId||!form.databaseName||!form.username||form.password.length<12">DB 구축 요청</el-button>
    </el-form>
    <el-table :data="rows" empty-text="관리형 구축 DB가 없습니다">
      <el-table-column label="DB / 작업"><template #default="{row}"><router-link :to="`/databases/${row.databaseId}`">DB #{{row.databaseId}}</router-link><br><router-link :to="`/jobs/${row.retireJobId??row.jobId}`">Job #{{row.retireJobId??row.jobId}}</router-link></template></el-table-column>
      <el-table-column label="상태"><template #default="{row}">{{labels[row.state]??row.state}}<p v-if="row.reason">{{row.reason}}</p></template></el-table-column>
      <el-table-column label="접속점"><template #default="{row}"><span v-if="row.publishedPort">Mac: 127.0.0.1:{{row.publishedPort}}<br>Docker: {{row.internalHost}}:3306<br>계정: {{row.serviceUsername}}</span><span v-else>검증된 접속점 없음</span></template></el-table-column>
      <el-table-column label="물리 식별"><template #default="{row}">UUID: {{row.serverUuid??'미확인'}}<br>볼륨: {{row.volumeId}}</template></el-table-column>
      <el-table-column label="정리"><template #default="{row}"><el-button :disabled="busy||!['AVAILABLE','QUARANTINED'].includes(row.state)||!row.runtimeId" @click="retire(row)">볼륨 보존 정리</el-button></template></el-table-column>
    </el-table>
    <p>초기 검증 완료와 현재 생존 상태는 다릅니다. 현재 SQL 관측은 DB 상세에서 확인하세요.</p>
  </el-card>
</template>
<style scoped>.budget-fields{display:flex;gap:16px;flex-wrap:wrap;margin:16px 0}.budget-fields label{display:flex;align-items:center;gap:8px}</style>
