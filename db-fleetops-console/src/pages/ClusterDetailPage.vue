<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessageBox } from "element-plus";
import { getApiErrorMessage } from "../api";
import {
  listManagedInstances,
  storeServiceCredential,
} from "../api/instanceApi";
import type { ManagedInstance } from "../api/instanceApi";
import {
  createCluster,
  getHACapabilities,
  createReplica,
  retireReplica,
  requestSwitchover,
  configureReadScaling,
} from "../api/clusterApi";
import type {
  CreateCluster,
  Replica,
  ReadScalingConfiguration,
} from "../api/clusterApi";

import HelpLabel from "../components/HelpLabel.vue";
import { scalingTerms } from "../features/read-scaling/scalingTerms";
import AutoScalingPanel from "../features/read-scaling/AutoScalingPanel.vue";
import HAPolicyForm from "../features/ha-policy/HAPolicyForm.vue";
import HAPolicyPanel from "../features/ha-policy/HAPolicyPanel.vue";
import {
  policyDraft,
  policyRequest,
  policyValidationError,
} from "../features/ha-policy/haPolicyForm";
import TransitionEvents from "../features/cluster-observation/components/TransitionEvents.vue";
import ClusterObservation from "../features/cluster-observation/ClusterObservation.vue";
import { useClusterObservation } from "../features/cluster-observation/useClusterObservation";
const instances = ref<ManagedInstance[]>([]);
const supportsCreationPolicy = ref(false);
const capabilityLoading = ref(true);
const route = useRoute();
const router = useRouter();
const selectedId = ref(
  typeof route.query.clusterId === "string" ? route.query.clusterId : "",
);
const {
  clusters,
  replicas,
  ha,
  scaling,
  cluster,
  error: observationError,
  loading,
  receivedAt,
  stale,
  now,
  elapsedMillis,
  refresh,
  clearSelection,
  selectedTransitionId,
  timeline,
  timelineError,
  timelineLoading,
  selectTransition,
} = useClusterObservation(selectedId, () =>
  route.query.databaseId ? Number(route.query.databaseId) : undefined,
);
const activeSection = computed(() => route.meta.clusterSection ?? "topology");
watch(selectedId, (id) => {
  if (
    id &&
    route.path.startsWith("/clusters/") &&
    route.query.clusterId !== id
  ) {
    void router.replace({
      path: route.path,
      query: { ...route.query, clusterId: id },
    });
  }
});
watch(
  () => route.query.clusterId,
  (id) => {
    if (typeof id === "string" && id !== selectedId.value) {
      selectedId.value = id;
      selectCluster();
    }
  },
);
const editingScaling = ref(false);
const scaleForm = reactive<ReadScalingConfiguration>({
  enabled: false,
  reporterId: "",
  reporterToken: "",
  capacityPerReplica: 0,
  targetP95Millis: 0,
  outSeconds: 60,
  inSeconds: 600,
  cooldownSeconds: 300,
});
function editScaling() {
  if (!scaling.value) return;
  error.value = "";
  const current = scaling.value;
  Object.assign(scaleForm, {
    enabled: current.enabled,
    reporterId: current.reporterId ?? "",
    reporterToken: "",
    capacityPerReplica: current.capacityPerReplica,
    targetP95Millis: current.targetP95Millis,
    outSeconds: current.outSeconds,
    inSeconds: current.inSeconds,
    cooldownSeconds: current.cooldownSeconds,
  });
  editingScaling.value = true;
}
async function saveScaling() {
  busy.value = true;
  try {
    await configureReadScaling(selectedId.value, scaleForm);
    scaleForm.reporterToken = "";
    editingScaling.value = false;
    await refresh();
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    busy.value = false;
  }
}
const metricStale = computed(
  () =>
    !scaling.value?.sample ||
    now.value - Date.parse(scaling.value.sample.end) > 30000,
);
const availablePrimaries = computed(() =>
  instances.value.filter(
    (instance) =>
      instance.state === "AVAILABLE" &&
      !clusters.value.some(
        (item) => item.primaryInstanceId === instance.instanceId,
      ),
  ),
);
const busy = ref(false);
const error = ref("");
const expanded = ref(false);
const form = reactive({
  primaryInstanceId: "",
  username: "",
  password: "",
  minimumReplicas: 2,
  maximumReplicas: 4,
});
const creationPolicy = ref(policyDraft());
const creationPolicyError = computed(() =>
  policyValidationError(creationPolicy.value),
);
let pendingCluster: CreateCluster | null = null;
const pendingReplica = new Map<string, string>();
const pendingRetirement = new Map<string, string>();
const pendingSwitchover = new Map<string, string>();
function selectCluster() {
  clearSelection();
  editingScaling.value = false;
  scaleForm.reporterToken = "";
  void refresh();
}

async function create() {
  if (busy.value || disposed) return;
  if (!supportsCreationPolicy.value) {
    error.value = "서버의 HA 전략 지원을 확인한 뒤 클러스터를 등록하세요.";
    return;
  }
  const input = { ...form };
  busy.value = true;
  error.value = "";
  try {
    if (!pendingCluster) {
      const haPolicy = policyRequest(creationPolicy.value);
      const credential = await storeServiceCredential(
        input.username,
        input.password,
      );
      if (disposed) return;
      pendingCluster = {
        requestId: crypto.randomUUID(),
        primaryInstanceId: input.primaryInstanceId,
        readCredentialRef: credential.credentialRef,
        minimumReplicas: input.minimumReplicas,
        maximumReplicas: input.maximumReplicas,
        haPolicy,
      };
    }
    const created = await createCluster(pendingCluster);
    if (disposed) return;
    selectedId.value = created.clusterId;
    pendingCluster = null;
    form.password = "";
    expanded.value = false;
    await refresh();
  } catch (failure) {
    if (!disposed) error.value = getApiErrorMessage(failure);
  } finally {
    if (!disposed) busy.value = false;
  }
}

async function addReplica() {
  const current = cluster.value;
  if (!current) return;
  try {
    await ElMessageBox.confirm(
      "전체 seed를 만들고 검증하는 동안 원본 쓰기를 최대 30초 중지합니다. 제한 시간을 넘기면 생성이 중단됩니다.",
      "Replica 생성",
      {
        confirmButtonText: "생성 요청",
        cancelButtonText: "취소",
        type: "warning",
      },
    );
  } catch {
    return;
  }
  busy.value = true;
  error.value = "";
  try {
    const requestId =
      pendingReplica.get(current.clusterId) ?? crypto.randomUUID();
    pendingReplica.set(current.clusterId, requestId);
    await createReplica(current, requestId);
    pendingReplica.delete(current.clusterId);
    await refresh();
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    busy.value = false;
  }
}

async function switchPrimary(replica: Replica) {
  const current = cluster.value;
  if (!current) return;
  try {
    await ElMessageBox.confirm(
      `후보 ${replica.instanceId}로 전환을 요청합니다. 기존 쓰기가 30초 안에 끝나지 않거나 데이터·차단 검증에 실패하면 중단합니다.`,
      "Switchover",
      {
        confirmButtonText: "전환 요청",
        cancelButtonText: "취소",
        type: "warning",
      },
    );
  } catch {
    return;
  }
  busy.value = true;
  error.value = "";
  const key = `${current.clusterId}:${replica.instanceId}:${current.topologyVersion}`;
  const requestId = pendingSwitchover.get(key) ?? crypto.randomUUID();
  pendingSwitchover.set(key, requestId);
  try {
    await requestSwitchover(
      current.clusterId,
      requestId,
      replica.instanceId,
      current.topologyVersion,
    );
    pendingSwitchover.delete(key);
    await refresh();
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    busy.value = false;
  }
}

async function retire(replica: Replica) {
  if (!cluster.value) return;
  const id = cluster.value.clusterId;
  busy.value = true;
  error.value = "";
  try {
    const requestId =
      pendingRetirement.get(replica.instanceId) ?? crypto.randomUUID();
    pendingRetirement.set(replica.instanceId, requestId);
    await retireReplica(id, replica.instanceId, requestId);
    pendingRetirement.delete(replica.instanceId);
    await refresh();
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    busy.value = false;
  }
}

let disposed = false;
onMounted(async () => {
  const [inventory, capabilities] = await Promise.allSettled([
    listManagedInstances(),
    getHACapabilities(),
  ]);
  if (disposed) return;
  if (inventory.status === "fulfilled") instances.value = inventory.value;
  else error.value = getApiErrorMessage(inventory.reason);
  if (capabilities.status === "fulfilled") {
    supportsCreationPolicy.value =
      capabilities.value.atomicClusterPolicy === true &&
      Array.isArray(capabilities.value.strategies) &&
      ["LOSSLESS", "BEST_EFFORT"].every((strategy) =>
        capabilities.value.strategies.includes(
          strategy as "LOSSLESS" | "BEST_EFFORT",
        ),
      );
  }
  capabilityLoading.value = false;
});
onUnmounted(() => {
  disposed = true;
});
</script>

<template>
  <div class="cluster-page">
    <div class="cluster-actions">
      <h1>클러스터 · HA</h1>
      <el-button @click="expanded = !expanded">클러스터 등록</el-button>
    </div>
    <el-alert
      v-if="observationError"
      :title="observationError"
      type="warning"
      :closable="false"
      show-icon
    />
    <p
      v-if="!loading && !clusters.length && !observationError"
      class="empty-observation"
    >
      등록된 클러스터가 없습니다. 관리형 MySQL을 구축한 뒤 클러스터를 등록하면
      실제 노드 관계와 헬스 체크 결과가 표시됩니다.
    </p>
    <p v-if="loading && !clusters.length" role="status">클러스터 조회 중…</p>
    <el-alert
      v-if="error"
      :title="error"
      type="error"
      :closable="false"
      show-icon
    />
    <el-card v-if="expanded" shadow="never">
      <el-form
        label-position="top"
        @submit.prevent="create"
        :disabled="busy"
        @input="pendingCluster = null"
      >
        <p v-if="capabilityLoading" role="status">
          서버의 HA 전략 지원 여부를 확인 중입니다.
        </p>
        <p v-else-if="!supportsCreationPolicy" role="alert">
          서버 업데이트가 필요하거나 연결할 수 없습니다. HA 정책을 함께 저장할
          수 없어 클러스터 등록을 중단합니다.
        </p>
        <el-form-item label="관리형 Primary"
          ><el-select
            v-model="form.primaryInstanceId"
            @change="pendingCluster = null"
          >
            <el-option
              v-for="instance in availablePrimaries"
              :key="instance.instanceId"
              :value="instance.instanceId"
              :label="`DB #${instance.databaseId} · ${instance.instanceId}`"
            /> </el-select
        ></el-form-item>
        <el-form-item label="읽기 전용 계정"
          ><el-input
            v-model="form.username"
            placeholder="orders_reader"
            autocomplete="off"
        /></el-form-item>
        <el-form-item label="읽기 계정 비밀번호"
          ><el-input
            v-model="form.password"
            type="password"
            autocomplete="new-password"
            show-password
        /></el-form-item>
        <div class="cluster-actions">
          <el-form-item label="최소 Replica"
            ><el-input-number
              v-model="form.minimumReplicas"
              :min="1"
              :max="4"
              @change="pendingCluster = null"
          /></el-form-item>
          <el-form-item label="최대 Replica"
            ><el-input-number
              v-model="form.maximumReplicas"
              :min="form.minimumReplicas"
              :max="4"
              @change="pendingCluster = null"
          /></el-form-item>
        </div>
        <HAPolicyForm
          v-model="creationPolicy"
          :disabled="busy"
          @update:model-value="pendingCluster = null"
        />
        <p v-if="creationPolicyError" role="status">
          {{ creationPolicyError }}
        </p>
        <p>
          읽기 계정은 기존 쓰기 계정과 다른 이름을 사용합니다. 등록 후 Replica를
          하나씩 생성하세요.
        </p>
        <el-button
          type="primary"
          native-type="submit"
          :loading="busy"
          :disabled="
            !supportsCreationPolicy ||
            !form.primaryInstanceId ||
            !form.username ||
            form.password.length < 12 ||
            !!creationPolicyError
          "
          >클러스터 등록</el-button
        >
      </el-form>
    </el-card>
    <el-select
      v-model="selectedId"
      placeholder="클러스터 선택"
      aria-label="클러스터 선택"
      @change="selectCluster"
    >
      <el-option
        v-for="item in clusters"
        :key="item.clusterId"
        :label="`DB #${item.primaryDatabaseId} 클러스터`"
        :value="item.clusterId"
      />
    </el-select>
    <template v-if="cluster">
      <nav class="cluster-actions" aria-label="관련 자산과 복구">
        <router-link :to="`/databases/${cluster.primaryDatabaseId}`"
          >DB #{{ cluster.primaryDatabaseId }} · 모니터링·백업</router-link
        >
        <router-link :to="`/jobs/recovery/${cluster.primaryDatabaseId}`"
          >격리 복구와 검증</router-link
        >
      </nav>
      <HAPolicyPanel
        v-if="activeSection === 'ha'"
        :key="cluster.clusterId"
        :cluster-id="cluster.clusterId"
        :ha="ha"
        :stale="stale"
        @saved="refresh"
      />
      <AutoScalingPanel
        v-if="scaling && activeSection === 'scaling'"
        :cluster="cluster"
        :scaling="scaling"
        :replicas="replicas"
        :stale="stale"
        :metric-stale="metricStale"
        :busy="busy"
        @configure="editScaling"
        @add="addReplica"
        @switchover="switchPrimary"
        @retire="retire"
      >
        <template #settings>
          <el-dialog
            v-model="editingScaling"
            title="Auto Scaling 설정"
            width="min(640px, 95vw)"
            @closed="scaleForm.reporterToken = ''"
          >
            <el-form
              label-position="top"
              :disabled="busy"
              class="scaling-form"
              @submit.prevent="saveScaling"
            >
              <p v-if="error" role="alert" class="scaling-error">
                {{ error }}
              </p>
              <el-form-item label="자동 증감"
                ><el-switch v-model="scaleForm.enabled"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel v-bind="scalingTerms.reporter" /></template
                ><el-input v-model="scaleForm.reporterId" maxlength="64"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel v-bind="scalingTerms.token" /></template
                ><el-input
                  v-model="scaleForm.reporterToken"
                  type="password"
                  autocomplete="new-password"
                  placeholder="최초 설정 32자 이상 · 공백이면 기존 값 유지"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel v-bind="scalingTerms.capacity" /></template
                ><el-input-number
                  v-model="scaleForm.capacityPerReplica"
                  :min="0.01"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel
                    :label="`${scalingTerms.latency.label} (ms)`"
                    :help="scalingTerms.latency.help" /></template
                ><el-input-number
                  v-model="scaleForm.targetP95Millis"
                  :min="0.01"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel
                    label="증설 판단 기간 (초)"
                    :help="scalingTerms.window.help" /></template
                ><el-input-number
                  v-model="scaleForm.outSeconds"
                  :min="60"
                  :max="3600"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel
                    label="축소 판단 기간 (초)"
                    :help="scalingTerms.window.help" /></template
                ><el-input-number
                  v-model="scaleForm.inSeconds"
                  :min="600"
                  :max="86400"
              /></el-form-item>
              <el-form-item>
                <template #label
                  ><HelpLabel
                    label="Cooldown (초)"
                    :help="scalingTerms.cooldown.help" /></template
                ><el-input-number
                  v-model="scaleForm.cooldownSeconds"
                  :min="300"
                  :max="86400"
              /></el-form-item>
              <p>
                정책 저장 시 판단 창을 초기화합니다. 전체 읽기 전용 요청을
                보고하는 계측기를 먼저 연결하세요. Primary 조회와 쓰기는
                제외합니다. Replica 생성은 기존 seed 절차를 사용하여 쓰기를 최대
                30초 일시 중지할 수 있으며, 제한을 넘으면 생성을 중단합니다.
              </p>
              <el-button type="primary" native-type="submit" :loading="busy"
                >저장</el-button
              >
              <el-button
                @click="
                  editingScaling = false;
                  scaleForm.reporterToken = '';
                "
                >취소</el-button
              >
            </el-form>
          </el-dialog>
        </template>
      </AutoScalingPanel>
      <ClusterObservation
        v-if="activeSection === 'topology'"
        :cluster="cluster"
        :replicas="replicas"
        :ha="ha"
        :stale="stale"
        :received-at="receivedAt"
        :elapsed-millis="elapsedMillis"
        :selected-transition-id="selectedTransitionId"
        :timeline="timeline"
      />
      <TransitionEvents
        v-if="activeSection === 'transitions'"
        :available="ha !== null"
        :transitions="ha?.transitions ?? []"
        :selected-id="selectedTransitionId"
        :timeline="timeline"
        :loading="timelineLoading"
        :error="timelineError"
        @select="selectTransition"
      />
    </template>
  </div>
</template>

<style scoped>
.scaling-form :deep(.el-input-number) {
  width: 100%;
}
.scaling-error {
  color: #9b3232;
  overflow-wrap: anywhere;
}
.empty-observation {
  padding: 32px;
  border: 1px solid #d9e1ea;
  background: #fff;
  border-radius: 12px;
  color: #526174;
  line-height: 1.8;
}
.cluster-page {
  display: grid;
  gap: 20px;
}
.cluster-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.cluster-actions h1 {
  margin: 0;
}
</style>
