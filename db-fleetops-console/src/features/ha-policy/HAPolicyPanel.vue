<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from "vue";
import { ElMessageBox } from "element-plus";
import type { HAStatus } from "../../api/clusterApi";
import { configureHA } from "../../api/clusterApi";
import { getApiErrorMessage } from "../../api/http";
import HAPolicyForm from "./HAPolicyForm.vue";
import {
  policyDraft,
  policyRequest,
  policyValidationError,
  strategyLabel,
} from "./haPolicyForm";
const props = defineProps<{
  clusterId: string;
  ha: HAStatus | null;
  stale: boolean;
}>();
const emit = defineEmits<{ saved: [] }>();
const editing = ref(false);
const saving = ref(false);
const error = ref("");
const draft = ref(policyDraft());
const editingClusterId = ref("");
let disposed = false;
onUnmounted(() => {
  disposed = true;
});
watch(
  () => props.clusterId,
  () => {
    editing.value = false;
    error.value = "";
  },
);
const validation = computed(() => policyValidationError(draft.value));
function edit() {
  if (!props.ha || props.stale || !props.ha.policy.strategy) return;
  draft.value = policyDraft(props.ha.policy);
  editingClusterId.value = props.clusterId;
  error.value = "";
  editing.value = true;
}
async function save() {
  if (
    saving.value ||
    validation.value ||
    editingClusterId.value !== props.clusterId
  )
    return;
  const clusterId = editingClusterId.value;
  const request = policyRequest(draft.value);
  saving.value = true;
  error.value = "";
  if (request.enabled) {
    try {
      await ElMessageBox.confirm(
        `${strategyLabel(request.strategy)} 전략으로 자동 Failover를 설정합니다. 현재 장애가 감지된 경우 전환 작업이 시작될 수 있습니다.${request.strategy === "BEST_EFFORT" ? " 미복제 트랜잭션이 유실될 수 있습니다." : ""}`,
        "HA 정책 저장",
        {
          confirmButtonText: "저장",
          cancelButtonText: "취소",
          type: "warning",
        },
      );
    } catch {
      saving.value = false;
      return;
    }
  }
  if (disposed || clusterId !== props.clusterId) return;
  try {
    await configureHA(clusterId, request);
    if (disposed || clusterId !== props.clusterId) return;
    editing.value = false;
    emit("saved");
  } catch (failure) {
    if (!disposed && clusterId === props.clusterId)
      error.value = getApiErrorMessage(failure);
  } finally {
    if (!disposed) saving.value = false;
  }
}
</script>
<template>
  <section class="policy-panel" aria-label="HA 정책">
    <div class="heading">
      <div>
        <strong>HA 정책</strong>
        <p v-if="ha">
          자동 Failover {{ ha.policy.enabled ? "활성" : "비활성" }} ·
          {{ strategyLabel(ha.policy.strategy) }} · 버전 {{ ha.policy.version }}
        </p>
        <p v-else>정책 조회 실패</p>
      </div>
      <el-button
        :disabled="!ha || !ha.policy.strategy || stale || saving"
        @click="edit"
        >HA 설정</el-button
      >
    </div>
    <p v-if="ha && !ha.policy.strategy" role="status" class="notice">
      서버 업데이트 후 전환 전략을 설정할 수 있습니다.
    </p>
    <p v-if="ha && !ha.policy.enabled" class="notice">
      자동 Failover가 비활성입니다. 장애를 감지해도 전환 작업을 생성하지
      않습니다.
    </p>
    <p v-if="ha?.policy.strategy === 'BEST_EFFORT'" class="notice">
      가용성 우선: Primary 종료 시 미복제 트랜잭션이 유실될 수 있습니다.
    </p>
    <p v-else-if="ha" class="hint">
      무손실 우선: Primary의 최종 GTID를 확인할 수 없으면 전환을 중단합니다.
    </p>
    <p v-if="stale" role="status" class="notice">
      최신 상태를 조회한 뒤 설정을 변경하세요.
    </p>
    <p
      v-else-if="ha?.assessment.state === 'CONFIRMED'"
      role="status"
      class="notice"
    >
      장애 감지 · {{ ha.assessment.reason }}
    </p>
    <el-dialog
      v-model="editing"
      title="HA 설정"
      width="min(620px, 95vw)"
      :close-on-click-modal="!saving"
      :show-close="!saving"
    >
      <form @submit.prevent="save">
        <HAPolicyForm
          v-model="draft"
          :disabled="saving"
          :failure-confirmed="ha?.assessment.state === 'CONFIRMED'"
        />
        <p v-if="validation" role="status" class="notice">{{ validation }}</p>
        <p v-if="error" role="alert" class="notice">
          {{ error }} 설정이 변경된 경우 닫고 다시 열어 최신 정책을 확인하세요.
        </p>
        <div class="actions">
          <el-button :disabled="saving" @click="editing = false">취소</el-button
          ><el-button
            type="primary"
            native-type="submit"
            :loading="saving"
            :disabled="!!validation"
            >저장</el-button
          >
        </div>
      </form>
    </el-dialog>
  </section>
</template>
<style scoped>
.policy-panel {
  padding: 20px;
  border: 1px solid #d9e1ea;
  border-radius: 10px;
  background: white;
  margin: 16px 0;
}
.heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
}
p {
  margin: 8px 0 0;
  font-size: 13px;
  line-height: 1.7;
}
.hint,
.heading p {
  color: #64748b;
}
.notice {
  color: #92400e;
}
.actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 20px;
}
</style>
