<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue';
import { ElMessageBox } from 'element-plus';
import {
  listManagedInstances,
  listProvisionHosts,
  listProvisionProfiles,
  storeServiceCredential,
  provisionInstance,
  retireInstance,
  setHostBudget,
} from '../api/instanceApi';
import type { ManagedInstance, ProvisionHost, ProvisionProfile, ProvisionRequest } from '../api/instanceApi';
import { getApiErrorMessage } from '../api';

const props = defineProps<{ databaseId?: number }>();
const emit = defineEmits<{ changed: [] }>();
const REFRESH_INTERVAL_MS = 5_000;
const BYTES_PER_GIB = 2 ** 30;
const MIN_SERVICE_PASSWORD_LENGTH = 12;
const RETIRABLE_INSTANCE_STATES = ['AVAILABLE', 'QUARANTINED'];
const instances = ref<ManagedInstance[]>([]);
const hosts = ref<ProvisionHost[]>([]);
const profiles = ref<ProvisionProfile[]>([]);
const visibleInstances = computed(() => instances.value.filter(
  (instance) => !props.databaseId || instance.databaseId === props.databaseId,
));
const errorMessage = ref('');
const isBusy = ref(false);
const isProvisionFormExpanded = ref(false);
const provisionForm = reactive({ hostId: '', profileId: '', databaseName: '', username: '', password: '' });
const hostBudget = reactive({ cpu: 0, memoryGiB: 0, storageGiB: 0 });
let pendingProvisionRequest: ProvisionRequest | null = null;
let refreshTimer: ReturnType<typeof setInterval> | undefined;

function invalidatePendingProvisionRequest() {
  pendingProvisionRequest = null;
}

function selectProvisionHost() {
  const selectedHost = hosts.value.find((host) => host.hostId === provisionForm.hostId);
  if (selectedHost) {
    hostBudget.cpu = selectedHost.cpuBudget;
    hostBudget.memoryGiB = selectedHost.memoryBudgetBytes / BYTES_PER_GIB;
    hostBudget.storageGiB = selectedHost.storageBudgetBytes / BYTES_PER_GIB;
  }
  invalidatePendingProvisionRequest();
}

function canRetireInstance(instance: ManagedInstance): boolean {
  return RETIRABLE_INSTANCE_STATES.includes(instance.state) && Boolean(instance.runtimeId);
}

async function refreshInstances() {
  try {
    instances.value = await listManagedInstances();
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  }
}

async function saveHostBudget() {
  isBusy.value = true;
  try {
    await setHostBudget(
      provisionForm.hostId,
      hostBudget.cpu,
      hostBudget.memoryGiB * BYTES_PER_GIB,
      hostBudget.storageGiB * BYTES_PER_GIB,
    );
    hosts.value = await listProvisionHosts();
    errorMessage.value = '';
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  } finally {
    isBusy.value = false;
  }
}

async function prepareProvisionRequest(): Promise<ProvisionRequest> {
  // 입력이 바뀌지 않은 재시도에서는 요청 ID와 자격 증명 참조를 재사용한다.
  if (!pendingProvisionRequest) {
    const credential = await storeServiceCredential(provisionForm.username, provisionForm.password);
    pendingProvisionRequest = {
      requestId: crypto.randomUUID(),
      hostId: provisionForm.hostId,
      profileId: provisionForm.profileId,
      databaseName: provisionForm.databaseName,
      credentialRef: credential.credentialRef,
    };
  }
  return pendingProvisionRequest;
}

async function createInstance() {
  isBusy.value = true;
  errorMessage.value = '';
  try {
    await provisionInstance(await prepareProvisionRequest());
    pendingProvisionRequest = null;
    provisionForm.password = '';
    isProvisionFormExpanded.value = false;
    await refreshInstances();
    emit('changed');
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  } finally {
    isBusy.value = false;
  }
}

async function retireManagedInstance(instance: ManagedInstance) {
  try {
    await ElMessageBox.confirm(
      '이 DB의 접속을 중단하고 컨테이너를 제거합니다. 데이터 볼륨과 디스크 예약은 보존됩니다.',
      'DB 정리',
      { type: 'warning', confirmButtonText: '볼륨을 보존하고 정리', cancelButtonText: '취소' },
    );
  } catch {
    return;
  }

  isBusy.value = true;
  try {
    await retireInstance(instance);
    await refreshInstances();
    emit('changed');
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  } finally {
    isBusy.value = false;
  }
}

async function loadProvisionOptions() {
  try {
    hosts.value = await listProvisionHosts();
    profiles.value = await listProvisionProfiles();
    provisionForm.profileId = profiles.value[0]?.id ?? '';
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
  }
}

onMounted(async () => {
  await refreshInstances();
  await loadProvisionOptions();
  refreshTimer = setInterval(refreshInstances, REFRESH_INTERVAL_MS);
});
onUnmounted(() => {
  if (refreshTimer) clearInterval(refreshTimer);
});

const instanceStateLabels: Record<string, string> = {
  PROVISIONING: '구축 중',
  AVAILABLE: '초기 검증 완료',
  QUARANTINED: '확인 필요',
  BLOCKED: '실행 차단',
  RETIRING: '정리 중',
  STOPPED: '컨테이너 정리 완료',
};
</script>

<template>
  <el-card shadow="never">
    <template #header>
      <div class="card-header">
        <span>FleetOps 관리형 DB</span>
        <el-button v-if="!databaseId" @click="isProvisionFormExpanded = !isProvisionFormExpanded">
          새 MySQL 구축
        </el-button>
      </div>
    </template>
    <el-alert v-if="errorMessage" :title="errorMessage" type="error" :closable="false" show-icon />
    <el-form v-if="isProvisionFormExpanded && !databaseId" label-position="top" @submit.prevent="createInstance">
      <el-form-item label="호스트">
        <el-select v-model="provisionForm.hostId" placeholder="등록된 Docker 호스트" @change="selectProvisionHost">
          <el-option
            v-for="host in hosts"
            :key="host.hostId"
            :value="host.hostId"
            :label="`Agent #${host.agentId} · ${host.hostId}`"
          />
        </el-select>
      </el-form-item>
      <p>추가 생성 예산입니다. 미설정이면 구축이 차단됩니다. DB 하나당 1 CPU · 메모리 1 GiB · 디스크 예약 10 GiB가 필요합니다.</p>
      <div class="budget-fields">
        <label>CPU <el-input-number v-model="hostBudget.cpu" :min="0" /></label>
        <label>메모리 GiB <el-input-number v-model="hostBudget.memoryGiB" :min="0" /></label>
        <label>디스크 GiB <el-input-number v-model="hostBudget.storageGiB" :min="0" /></label>
        <el-button :disabled="!provisionForm.hostId || isBusy" @click="saveHostBudget">예산 저장</el-button>
      </div>
      <el-form-item label="검증된 프로필">
        <el-select v-model="provisionForm.profileId" @change="invalidatePendingProvisionRequest">
          <el-option v-for="profile in profiles" :key="profile.id" :value="profile.id" :label="profile.id" />
        </el-select>
      </el-form-item>
      <el-form-item label="업무 스키마">
        <el-input v-model="provisionForm.databaseName" placeholder="orders" @input="invalidatePendingProvisionRequest" />
      </el-form-item>
      <el-form-item label="서비스 계정">
        <el-input
          v-model="provisionForm.username"
          placeholder="orders_app"
          autocomplete="off"
          @input="invalidatePendingProvisionRequest"
        />
      </el-form-item>
      <el-form-item label="서비스 비밀번호 (12~128자)">
        <el-input
          v-model="provisionForm.password"
          type="password"
          autocomplete="new-password"
          show-password
          @input="invalidatePendingProvisionRequest"
        />
      </el-form-item>
      <p>서비스 계정에는 해당 스키마의 조회·입력·수정·삭제만 허용합니다. 관리 계정은 자동 생성됩니다. 접속은 Mac 로컬 포트와 전용 Docker 네트워크로 제한합니다.</p>
      <el-button
        type="primary"
        native-type="submit"
        :loading="isBusy"
        :disabled="!provisionForm.hostId || !provisionForm.databaseName || !provisionForm.username
          || provisionForm.password.length < MIN_SERVICE_PASSWORD_LENGTH"
      >
        DB 구축 요청
      </el-button>
    </el-form>
    <el-table :data="visibleInstances" empty-text="관리형 구축 DB가 없습니다">
      <el-table-column label="DB / 작업">
        <template #default="{ row }">
          <router-link :to="`/databases/${row.databaseId}`">DB #{{ row.databaseId }}</router-link><br>
          <router-link :to="`/jobs/${row.retireJobId ?? row.jobId}`">
            Job #{{ row.retireJobId ?? row.jobId }}
          </router-link>
        </template>
      </el-table-column>
      <el-table-column label="상태">
        <template #default="{ row }">
          {{ instanceStateLabels[row.state] ?? row.state }}
          <p v-if="row.reason">{{ row.reason }}</p>
        </template>
      </el-table-column>
      <el-table-column label="접속점">
        <template #default="{ row }">
          <span v-if="row.publishedPort">
            Mac: 127.0.0.1:{{ row.publishedPort }}<br>
            Docker: {{ row.internalHost }}:3306<br>
            계정: {{ row.serviceUsername }}
          </span>
          <span v-else>검증된 접속점 없음</span>
        </template>
      </el-table-column>
      <el-table-column label="물리 식별">
        <template #default="{ row }">
          UUID: {{ row.serverUuid ?? '미확인' }}<br>
          볼륨: {{ row.volumeId }}
        </template>
      </el-table-column>
      <el-table-column label="정리">
        <template #default="{ row }">
          <el-button :disabled="isBusy || !canRetireInstance(row)" @click="retireManagedInstance(row)">
            볼륨 보존 정리
          </el-button>
        </template>
      </el-table-column>
    </el-table>
    <p>초기 검증 완료와 현재 생존 상태는 다릅니다. 현재 SQL 관측은 DB 상세에서 확인하세요.</p>
  </el-card>
</template>

<style scoped>
.budget-fields {
  display: flex;
  gap: 16px;
  flex-wrap: wrap;
  margin: 16px 0;
}

.budget-fields label {
  display: flex;
  align-items: center;
  gap: 8px;
}
</style>
