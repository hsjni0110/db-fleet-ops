<script setup lang="ts">
import { onMounted,onUnmounted,reactive,ref } from 'vue';
import { ElMessageBox } from 'element-plus';
import { http } from '../api/http';
import { getApiErrorMessage } from '../api';
const props=defineProps<{databaseId:number}>();
interface Artifact {id:number;sourceUuid:string;scope:string;version:string;state:string;confirmedAt:string|null;receivedFile:string|null;receivedPosition:number;confirmedFile:string|null;confirmedPosition:number;pinned:boolean;deletionCandidate:boolean;reason:string|null;referenceOwners:string[];retireJobId:number|null;createdAt:string}
const form=reactive({enabled:false,intervalSeconds:3600,retentionDays:7});
const offset=ref(0);
const artifacts=ref<Artifact[]>([]),error=ref(''),busy=ref(false),lastJobId=ref<number|null>(null);
let timer:ReturnType<typeof setInterval>|undefined;
const base=()=>`/api/databases/${props.databaseId}/protection`;
async function refresh(){try{lastJobId.value=(await http.get(`${base()}/policy`)).data?.lastJobId??null;artifacts.value=(await http.get<Artifact[]>(`${base()}/artifacts?offset=${offset.value}`)).data;}catch(e){error.value=getApiErrorMessage(e);}}
async function page(delta:number){offset.value=Math.max(0,offset.value+delta);await refresh();}
async function save(){busy.value=true;try{const result=(await http.put(`${base()}/policy`,form)).data;lastJobId.value=result.lastJobId;error.value='';await refresh();}catch(e){error.value=getApiErrorMessage(e);}finally{busy.value=false;}}
async function releaseReference(owner:string){
  if(!/^(run|preparation)-[0-9]+$/.test(owner))return;
  try{await ElMessageBox.confirm(`${owner}의 백업 참조를 해제합니다. 해당 계획은 다시 실행할 수 없으며 실행 중인 작업은 해제가 차단됩니다.`,'복구 참조 해제',{confirmButtonText:'참조 해제',cancelButtonText:'취소',type:'warning'});}catch{return;}
  busy.value=true;try{const [kind,id]=owner.split('-');await http.post(`/api/v1/database-instances/${props.databaseId}/recoveries/${kind==='preparation'?'preparations/':''}${id}/release-artifacts`);await refresh();}catch(e){error.value=getApiErrorMessage(e);}finally{busy.value=false;}
}
async function remove(row:Artifact){
  try{await ElMessageBox.confirm('이 백업과 연결된 Binlog 파일을 삭제합니다. 해당 자료로 복구할 수 있는 구간도 사라집니다. 복구 참조가 생기면 삭제는 차단됩니다.','만료 자료 정리',{type:'warning',confirmButtonText:'백업·로그 삭제 요청',cancelButtonText:'취소'});}catch{return;}
  busy.value=true;try{await http.post(`${base()}/artifacts/${row.id}/retire`,{requestId:crypto.randomUUID()});await refresh();}catch(e){error.value=getApiErrorMessage(e);}finally{busy.value=false;}
}
onMounted(async()=>{try{const policy=(await http.get(`${base()}/policy`)).data;if(policy){Object.assign(form,{enabled:policy.enabled,intervalSeconds:policy.intervalSeconds,retentionDays:policy.retentionDays});lastJobId.value=policy.lastJobId;}}catch(e){error.value=getApiErrorMessage(e);}await refresh();timer=setInterval(refresh,10000);});
onUnmounted(()=>{if(timer)clearInterval(timer);});
const labels:Record<string,string>={VALIDATED:'덤프 복원 검증 완료 · 로그 수집 대기',AVAILABLE:'확정 구간 사용 가능',INVALID:'수집·파일 확인 필요',UNKNOWN:'근거 또는 현재 저장소 확인 필요',DELETING:'정리 중',DELETED:'파일 정리 완료'};
</script>
<template>
  <el-card shadow="never">
    <template #header>백업·복구 가능 범위</template>
    <el-alert v-if="error" :title="error" type="error" :closable="false" />
    <el-form label-position="top" @submit.prevent="save">
      <el-form-item label="정기 백업·Binlog 보호"><el-switch v-model="form.enabled" /></el-form-item>
      <el-form-item label="백업 주기 (초, 최소 60)"><el-input-number v-model="form.intervalSeconds" :min="60" :max="31536000" /></el-form-item>
      <el-form-item label="보존 기간 (일)"><el-input-number v-model="form.retentionDays" :min="1" :max="3650" /></el-form-item>
      <el-button native-type="submit" type="primary" :loading="busy">보호 정책 저장</el-button>
      <router-link v-if="lastJobId" :to="`/jobs/${lastJobId}`">최근 정책 Job #{{lastJobId}}</router-link>
    </el-form>
    <p>만료 자료는 자동 삭제하지 않습니다. 수신 위치와 확정 위치는 다르며, 실제 복구에는 파일 무결성·연속성·버전 검증이 필요합니다.</p>
    <el-table :data="artifacts" empty-text="기록된 보호 산출물이 없습니다">
      <el-table-column label="백업 / 출처"><template #default="{row}">#{{row.id}} · {{row.scope}}<br>{{row.version||'버전 미확인'}}<br>{{row.sourceUuid||'출처 미확인'}}</template></el-table-column>
      <el-table-column label="상태"><template #default="{row}">{{labels[row.state]??row.state}}<p v-if="row.reason">{{row.reason}}</p></template></el-table-column>
      <el-table-column label="수신 / 영속 확정"><template #default="{row}">수신: {{row.receivedFile??'—'}}:{{row.receivedPosition}}<br>확정: {{row.confirmedFile??'—'}}:{{row.confirmedPosition}}<br>기준: {{row.createdAt}}<br>끝점: {{row.confirmedAt??'미확정'}}</template></el-table-column>
      <el-table-column label="보존"><template #default="{row}"><span v-if="row.pinned">복구 참조 중 <el-button v-for="owner in row.referenceOwners" :key="owner" :disabled="busy" @click="releaseReference(owner)">{{owner}} 참조 해제</el-button></span><span v-else-if="row.deletionCandidate">만료 · 삭제 후보</span><span v-else>보존 중</span><br><el-button :disabled="busy||!row.deletionCandidate" @click="remove(row)">만료 자료 정리</el-button><router-link v-if="row.retireJobId" :to="`/jobs/${row.retireJobId}`">정리 Job #{{row.retireJobId}}</router-link></template></el-table-column>
    </el-table>
    <div aria-label="백업 이력 페이지">
      <el-button :disabled="busy||offset===0" @click="page(-100)">이전 100개</el-button>
      <span>{{offset+1}}번째부터 {{artifacts.length}}개</span>
      <el-button :disabled="busy||artifacts.length<100" @click="page(100)">과거 100개</el-button>
    </div>
    <p>격리 복구는 기존 복구 화면에서 수행합니다. 복구본 검증만으로 서비스가 전환되지는 않습니다.</p>
  </el-card>
</template>
