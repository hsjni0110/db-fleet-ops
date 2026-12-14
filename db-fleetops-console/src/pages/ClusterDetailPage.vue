<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue';
import { ElMessageBox } from 'element-plus';
import { getApiErrorMessage } from '../api';
import { listManagedInstances, storeServiceCredential } from '../api/instanceApi';
import type { ManagedInstance } from '../api/instanceApi';
import { createCluster, createReplica, listClusters, listReplicas, retireReplica } from '../api/clusterApi';
import type { Cluster, CreateCluster, Replica } from '../api/clusterApi';

const clusters = ref<Cluster[]>([]);
const instances = ref<ManagedInstance[]>([]);
const replicas = ref<Replica[]>([]);
const selectedId = ref('');
const cluster = computed(() => clusters.value.find(item => item.clusterId === selectedId.value));
const availablePrimaries = computed(() => instances.value.filter(instance => instance.state === 'AVAILABLE'
  && !clusters.value.some(item => item.primaryInstanceId === instance.instanceId)));
const readyCount = computed(() => replicas.value.filter(replica => replica.eligible).length);
const busy = ref(false);
const error = ref('');
const expanded = ref(false);
const form = reactive({ primaryInstanceId: '', username: '', password: '', minimumReplicas: 2, maximumReplicas: 4 });
let pendingCluster: CreateCluster | null = null;
const pendingReplica = new Map<string, string>();
const pendingRetirement = new Map<string, string>();
let timer: ReturnType<typeof setInterval> | undefined;
let refreshing = false;

async function refresh() {
  if (refreshing) return;
  refreshing = true;
  try {
    clusters.value = await listClusters();
    if (!selectedId.value) selectedId.value = clusters.value[0]?.clusterId ?? '';
    const id = selectedId.value;
    const rows = id ? await listReplicas(id) : [];
    if (selectedId.value === id) replicas.value = rows;
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    refreshing = false;
  }
}

function selectCluster() {
  replicas.value = [];
  refresh();
}

async function create() {
  busy.value = true;
  error.value = '';
  try {
    if (!pendingCluster) {
      const credential = await storeServiceCredential(form.username, form.password);
      pendingCluster = { requestId: crypto.randomUUID(), primaryInstanceId: form.primaryInstanceId,
        readCredentialRef: credential.credentialRef, minimumReplicas: form.minimumReplicas, maximumReplicas: form.maximumReplicas };
    }
    const created = await createCluster(pendingCluster);
    selectedId.value = created.clusterId;
    pendingCluster = null;
    form.password = '';
    expanded.value = false;
    await refresh();
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    busy.value = false;
  }
}

async function addReplica() {
  const current = cluster.value;
  if (!current) return;
  try {
    await ElMessageBox.confirm('전체 seed를 만들고 검증하는 동안 원본 쓰기를 최대 30초 중지합니다. 제한 시간을 넘기면 생성이 중단됩니다.',
      'Replica 생성', { confirmButtonText: '생성 요청', cancelButtonText: '취소', type: 'warning' });
  } catch { return; }
  busy.value = true;
  error.value = '';
  try {
    const requestId = pendingReplica.get(current.clusterId) ?? crypto.randomUUID();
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

async function retire(replica: Replica) {
  if (!cluster.value) return;
  const id = cluster.value.clusterId;
  busy.value = true;
  error.value = '';
  try {
    const requestId = pendingRetirement.get(replica.instanceId) ?? crypto.randomUUID();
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

onMounted(async () => {
  await refresh();
  try { instances.value = await listManagedInstances(); }
  catch (failure) { error.value = getApiErrorMessage(failure); }
  timer = setInterval(refresh, 5000);
});
onUnmounted(() => { if (timer) clearInterval(timer); });
const routingLabels: Record<string, string> = { PENDING: '반영 대기', APPLIED: '반영 확인', ERROR: '반영 실패', STALE: '확인 만료' };
const labels: Record<string, string> = { CREATING: '생성·seed 검증 중', CATCHING_UP: '동기화·관측 대기', READY: '읽기 조건 충족',
  DRAINING: '기존 연결 배출 중', STOPPED: '중지·볼륨 보존', QUARANTINED: '격리·확인 필요', BLOCKED: '실행 차단' };
</script>

<template>
  <div class="cluster-page">
    <div class="cluster-actions"><h1>클러스터와 읽기 사본</h1><el-button @click="expanded = !expanded">클러스터 등록</el-button></div>
    <el-alert v-if="error" :title="error" type="error" :closable="false" show-icon />
    <el-card v-if="expanded" shadow="never">
      <el-form label-position="top" @submit.prevent="create" @input="pendingCluster = null">
        <el-form-item label="관리형 Primary"><el-select v-model="form.primaryInstanceId" @change="pendingCluster = null">
          <el-option v-for="instance in availablePrimaries" :key="instance.instanceId" :value="instance.instanceId" :label="`DB #${instance.databaseId} · ${instance.instanceId}`" />
        </el-select></el-form-item>
        <el-form-item label="분산 읽기 전용 계정"><el-input v-model="form.username" placeholder="orders_reader" autocomplete="off" /></el-form-item>
        <el-form-item label="읽기 계정 비밀번호"><el-input v-model="form.password" type="password" autocomplete="new-password" show-password /></el-form-item>
        <div class="cluster-actions">
          <el-form-item label="최소 Replica"><el-input-number v-model="form.minimumReplicas" :min="1" :max="4" @change="pendingCluster = null" /></el-form-item>
          <el-form-item label="최대 Replica"><el-input-number v-model="form.maximumReplicas" :min="form.minimumReplicas" :max="4" @change="pendingCluster = null" /></el-form-item>
        </div>
        <p>읽기 계정은 기존 쓰기 계정과 다른 이름을 사용합니다. 등록 후 Replica를 하나씩 생성하세요.</p>
        <el-button type="primary" native-type="submit" :loading="busy" :disabled="!form.primaryInstanceId || !form.username || form.password.length < 12">클러스터 등록</el-button>
      </el-form>
    </el-card>
    <el-select v-model="selectedId" placeholder="클러스터 선택" aria-label="클러스터 선택" @change="selectCluster">
      <el-option v-for="item in clusters" :key="item.clusterId" :label="item.clusterId" :value="item.clusterId" />
    </el-select>
    <template v-if="cluster">
      <el-alert :title="cluster.limitation" type="info" :closable="false" />
      <el-card shadow="never">
        <template #header><div class="cluster-actions"><strong>읽기 조건 충족 {{ readyCount }} / 목표 {{ cluster.targetReplicas }}</strong>
          <el-button type="primary" :disabled="busy || replicas.some(item => ['CREATING', 'DRAINING'].includes(item.state))" @click="addReplica">Replica 추가</el-button>
        </div></template>
        <p>쓰기·최신 읽기: {{ cluster.writePort ? `127.0.0.1:${cluster.writePort}` : '첫 Replica 생성 후 제공' }}</p>
        <p>분산 읽기: {{ cluster.readPort ? `127.0.0.1:${cluster.readPort}` : '첫 Replica 생성 후 제공' }} · 계정 {{ cluster.readUsername }}</p>
        <p>적격 Replica가 없으면 읽기 요청은 실패합니다. Primary로 자동 우회하지 않습니다. 실제 읽기 분산을 보려면 연결 풀을 재연결하세요.</p>
        <p>지원 범위: 같은 Docker 호스트의 MySQL 8.4.13 · PK가 있는 InnoDB 기본 테이블. 최소 {{ cluster.minimumReplicas }} / 최대 {{ cluster.maximumReplicas }}개.</p>
      </el-card>
      <el-table :data="replicas" empty-text="Replica를 추가하면 생성·동기화 결과가 표시됩니다">
        <el-table-column label="사본 / 작업" min-width="180"><template #default="{ row }">
          <span>{{ row.instanceId }}</span><br><router-link :to="`/jobs/${row.retireJobId ?? row.jobId}`">Job #{{ row.retireJobId ?? row.jobId }}</router-link>
        </template></el-table-column>
        <el-table-column label="상태" min-width="180"><template #default="{ row }">{{ labels[row.state] ?? row.state }}<p v-if="row.reason">{{ row.reason }}</p></template></el-table-column>
        <el-table-column label="관측" min-width="180"><template #default="{ row }">{{ row.observedAt ?? '관측 전' }}<br>Lag {{ row.observation.lagSeconds ?? '미확인' }}초<br>읽기 조건 {{ row.eligible ? '충족' : '미충족' }}<br>라우팅 {{ routingLabels[row.routingState] ?? row.routingState }}</template></el-table-column>
        <el-table-column label="UUID / 볼륨" min-width="180"><template #default="{ row }">{{ row.serverUuid ?? '생성 전' }}<br>{{ row.volumeId }}</template></el-table-column>
        <el-table-column label="배출" width="150"><template #default="{ row }"><el-button :disabled="busy || row.state !== 'READY' || readyCount <= cluster.minimumReplicas" @click="retire(row)">연결 배출 후 정리</el-button></template></el-table-column>
        <el-table-column type="expand"><template #default="{ row }"><div class="evidence"><h3>생성·GTID 검증 근거</h3><pre>{{ JSON.stringify(row.evidence, null, 2) }}</pre><h3>최근 복제 관측</h3><pre>{{ JSON.stringify(row.observation, null, 2) }}</pre></div></template></el-table-column>
      </el-table>
      <p>정상 축소는 연결이 10초 안에 모두 종료되어야 합니다. 남아 있으면 축소를 취소하고 목표 수를 유지합니다. 정리 후에도 데이터 볼륨은 보존합니다.</p>
    </template>
  </div>
</template>

<style scoped>
.cluster-page { display: grid; gap: 20px; }
.cluster-actions { display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap; }
.cluster-actions h1 { margin: 0; }
.evidence { padding: 20px; }
.evidence pre { overflow: auto; max-height: 400px; white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
