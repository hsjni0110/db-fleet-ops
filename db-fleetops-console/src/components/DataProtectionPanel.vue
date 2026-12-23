<script setup lang="ts">
import { onMounted, onUnmounted, reactive, ref } from 'vue';
import { ElMessageBox } from 'element-plus';
import { getApiErrorMessage } from '../api';
import {
  getProtectionPolicy,
  listProtectionArtifacts,
  releaseProtectionReference,
  retireProtectionArtifact,
  saveProtectionPolicy,
} from '../api/protectionApi';
import type { ProtectionArtifact, ProtectionPolicyInput } from '../api/protectionApi';

const props = defineProps<{ databaseId: number }>();
const ARTIFACT_PAGE_SIZE = 100;
const REFRESH_INTERVAL_MS = 10_000;
const MIN_BACKUP_INTERVAL_SECONDS = 60;
const MAX_BACKUP_INTERVAL_SECONDS = 31_536_000;
const MAX_RETENTION_DAYS = 3_650;
const policyForm = reactive<ProtectionPolicyInput>({
  enabled: false,
  intervalSeconds: 3_600,
  retentionDays: 7,
});
const artifactOffset = ref(0);
const artifacts = ref<ProtectionArtifact[]>([]);
const errorMessage = ref('');
const isBusy = ref(false);
const lastPolicyJobId = ref<number | null>(null);
let refreshTimer: ReturnType<typeof setInterval> | undefined;

async function refreshProtectionStatus() {
  try {
    const policy = await getProtectionPolicy(props.databaseId);
    lastPolicyJobId.value = policy?.lastJobId ?? null;
    artifacts.value = await listProtectionArtifacts(props.databaseId, artifactOffset.value);
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  }
}

async function changeArtifactPage(direction: number) {
  artifactOffset.value = Math.max(0, artifactOffset.value + direction * ARTIFACT_PAGE_SIZE);
  await refreshProtectionStatus();
}

async function savePolicy() {
  isBusy.value = true;
  try {
    const policy = await saveProtectionPolicy(props.databaseId, policyForm);
    lastPolicyJobId.value = policy.lastJobId;
    errorMessage.value = '';
    await refreshProtectionStatus();
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  } finally {
    isBusy.value = false;
  }
}

async function releaseRecoveryReference(owner: string) {
  if (!/^(run|preparation)-[0-9]+$/.test(owner)) return;

  try {
    await ElMessageBox.confirm(
      `${owner}의 백업 참조를 해제합니다. 해당 계획은 다시 실행할 수 없으며 실행 중인 작업은 해제가 차단됩니다.`,
      '복구 참조 해제',
      { confirmButtonText: '참조 해제', cancelButtonText: '취소', type: 'warning' },
    );
  } catch {
    return;
  }

  isBusy.value = true;
  try {
    await releaseProtectionReference(props.databaseId, owner);
    await refreshProtectionStatus();
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  } finally {
    isBusy.value = false;
  }
}

async function retireArtifact(artifact: ProtectionArtifact) {
  try {
    await ElMessageBox.confirm(
      '이 백업과 연결된 Binlog 파일을 삭제합니다. 해당 자료로 복구할 수 있는 구간도 사라집니다. 복구 참조가 생기면 삭제는 차단됩니다.',
      '만료 자료 정리',
      { type: 'warning', confirmButtonText: '백업·로그 삭제 요청', cancelButtonText: '취소' },
    );
  } catch {
    return;
  }

  isBusy.value = true;
  try {
    await retireProtectionArtifact(props.databaseId, artifact.id);
    await refreshProtectionStatus();
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  } finally {
    isBusy.value = false;
  }
}

async function loadPolicyForm() {
  try {
    const policy = await getProtectionPolicy(props.databaseId);
    if (policy) {
      Object.assign(policyForm, {
        enabled: policy.enabled,
        intervalSeconds: policy.intervalSeconds,
        retentionDays: policy.retentionDays,
      });
      lastPolicyJobId.value = policy.lastJobId;
    }
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  }
}

onMounted(async () => {
  await loadPolicyForm();
  await refreshProtectionStatus();
  refreshTimer = setInterval(refreshProtectionStatus, REFRESH_INTERVAL_MS);
});
onUnmounted(() => {
  if (refreshTimer) clearInterval(refreshTimer);
});

const artifactStateLabels: Record<string, string> = {
  VALIDATED: '덤프 복원 검증 완료 · 로그 수집 대기',
  AVAILABLE: '확정 구간 사용 가능',
  INVALID: '수집·파일 확인 필요',
  UNKNOWN: '근거 또는 현재 저장소 확인 필요',
  DELETING: '정리 중',
  DELETED: '파일 정리 완료',
};
</script>

<template>
  <el-card shadow="never">
    <template #header>백업·복구 가능 범위</template>
    <el-alert v-if="errorMessage" :title="errorMessage" type="error" :closable="false" />
    <el-form label-position="top" @submit.prevent="savePolicy">
      <el-form-item label="정기 백업·Binlog 보호">
        <el-switch v-model="policyForm.enabled" />
      </el-form-item>
      <el-form-item label="백업 주기 (초, 최소 60)">
        <el-input-number
          v-model="policyForm.intervalSeconds"
          :min="MIN_BACKUP_INTERVAL_SECONDS"
          :max="MAX_BACKUP_INTERVAL_SECONDS"
        />
      </el-form-item>
      <el-form-item label="보존 기간 (일)">
        <el-input-number v-model="policyForm.retentionDays" :min="1" :max="MAX_RETENTION_DAYS" />
      </el-form-item>
      <el-button native-type="submit" type="primary" :loading="isBusy">보호 정책 저장</el-button>
      <router-link v-if="lastPolicyJobId" :to="`/jobs/${lastPolicyJobId}`">
        최근 정책 Job #{{ lastPolicyJobId }}
      </router-link>
    </el-form>
    <p>만료 자료는 자동 삭제하지 않습니다. 수신 위치와 확정 위치는 다르며, 실제 복구에는 파일 무결성·연속성·버전 검증이 필요합니다.</p>
    <el-table :data="artifacts" empty-text="기록된 보호 산출물이 없습니다">
      <el-table-column label="백업 / 출처">
        <template #default="{ row }">
          #{{ row.id }} · {{ row.scope }}<br>
          {{ row.version || '버전 미확인' }}<br>
          {{ row.sourceUuid || '출처 미확인' }}
        </template>
      </el-table-column>
      <el-table-column label="상태">
        <template #default="{ row }">
          {{ artifactStateLabels[row.state] ?? row.state }}
          <p v-if="row.reason">{{ row.reason }}</p>
        </template>
      </el-table-column>
      <el-table-column label="수신 / 영속 확정">
        <template #default="{ row }">
          수신: {{ row.receivedFile ?? '—' }}:{{ row.receivedPosition }}<br>
          확정: {{ row.confirmedFile ?? '—' }}:{{ row.confirmedPosition }}<br>
          기준: {{ row.createdAt }}<br>
          끝점: {{ row.confirmedAt ?? '미확정' }}
        </template>
      </el-table-column>
      <el-table-column label="보존">
        <template #default="{ row }">
          <span v-if="row.pinned">
            복구 참조 중
            <el-button
              v-for="owner in row.referenceOwners"
              :key="owner"
              :disabled="isBusy"
              @click="releaseRecoveryReference(owner)"
            >
              {{ owner }} 참조 해제
            </el-button>
          </span>
          <span v-else-if="row.deletionCandidate">만료 · 삭제 후보</span>
          <span v-else>보존 중</span><br>
          <el-button :disabled="isBusy || !row.deletionCandidate" @click="retireArtifact(row)">
            만료 자료 정리
          </el-button>
          <router-link v-if="row.retireJobId" :to="`/jobs/${row.retireJobId}`">
            정리 Job #{{ row.retireJobId }}
          </router-link>
        </template>
      </el-table-column>
    </el-table>
    <div aria-label="백업 이력 페이지">
      <el-button :disabled="isBusy || artifactOffset === 0" @click="changeArtifactPage(-1)">
        이전 {{ ARTIFACT_PAGE_SIZE }}개
      </el-button>
      <span>{{ artifactOffset + 1 }}번째부터 {{ artifacts.length }}개</span>
      <el-button :disabled="isBusy || artifacts.length < ARTIFACT_PAGE_SIZE" @click="changeArtifactPage(1)">
        과거 {{ ARTIFACT_PAGE_SIZE }}개
      </el-button>
    </div>
    <p>격리 복구는 기존 복구 화면에서 수행합니다. 복구본 검증만으로 서비스가 전환되지는 않습니다.</p>
  </el-card>
</template>
