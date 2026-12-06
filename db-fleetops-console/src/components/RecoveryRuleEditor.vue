<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue';
import { http } from '../api/http';
import { getApiErrorMessage } from '../api';
interface Rule { id?: string; name: string; query: string }
const props=defineProps<{ databaseId: number; disabled?: boolean }>();
const emit=defineEmits<{saved: []; dirty: [value: boolean]}>();
const rules=ref<Rule[]>([]), original=ref('[]'), busy=ref(false), error=ref('');
const dirty=computed(()=>JSON.stringify(rules.value)!==original.value);
watch(dirty,value=>emit('dirty',value));
const url=computed(()=>`/api/v1/database-instances/${props.databaseId}/recovery-rules`);
async function save() {
  busy.value=true;error.value='';
  try { rules.value=(await http.put<Rule[]>(url.value,rules.value)).data;original.value=JSON.stringify(rules.value);emit('saved'); }
  catch(e) { error.value=getApiErrorMessage(e); } finally {busy.value=false;}
}
onMounted(async()=>{try {rules.value=(await http.get<Rule[]>(url.value)).data;original.value=JSON.stringify(rules.value);}catch(e){error.value=getApiErrorMessage(e);}});
</script>
<template>
  <details class="rule-editor">
    <summary>검증 규칙 ({{rules.length}}개)</summary>
    <p>위반 건수 조회 SQL. 0건 통과. 저장 후 다음 복구부터 적용.</p>
    <el-alert v-if="error" :title="error" type="error" :closable="false"/>
    <fieldset :disabled="busy || disabled">
      <div v-for="(rule,index) in rules" :key="index" class="rule-fields">
        <label>규칙 이름<input v-model="rule.name" :aria-label="`규칙 이름 ${index+1}`" maxlength="120" placeholder="예: 주문 없는 상세 항목"/></label>
        <label>검증 SQL<textarea v-model="rule.query" :aria-label="`검증 SQL ${index+1}`" rows="4" maxlength="8000" placeholder="SELECT COUNT(*) FROM 테이블 WHERE 위반_조건" spellcheck="false"/></label>
        <el-button text type="danger" @click="rules.splice(index,1)">규칙 삭제</el-button>
      </div>
      <el-button :disabled="busy || disabled || rules.length>=20" @click="rules.push({name:'',query:''})">규칙 추가</el-button>
      <el-button v-if="dirty" type="primary" :loading="busy" @click="save">규칙 저장</el-button>
      <el-button v-if="dirty" :disabled="busy || disabled" @click="rules=JSON.parse(original)">변경 취소</el-button>
    </fieldset>
    <p v-if="dirty">미저장 변경 있음. 규칙 저장 또는 변경 취소 필요.</p>
  </details>
</template>
<style scoped>
.rule-editor{margin:20px 0}.rule-editor summary{font-weight:600;cursor:pointer}.rule-editor fieldset{border:0;padding:0}.rule-fields{padding:12px 0;border-top:1px solid var(--el-border-color-light)}label{display:block;margin:8px 0}input,textarea{display:block;box-sizing:border-box;width:100%;margin-top:6px;padding:8px;font:inherit;border:1px solid var(--el-border-color);border-radius:4px;color:var(--el-text-color-primary);background:var(--el-bg-color)}textarea{font-family:monospace;resize:vertical}
</style>
