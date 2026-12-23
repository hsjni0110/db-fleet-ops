<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref } from 'vue';
import { useRoute } from 'vue-router';
import { ElMessageBox } from 'element-plus';
import { getApiErrorMessage } from '../api';
import { listManagedInstances, storeServiceCredential } from '../api/instanceApi';
import type { ManagedInstance } from '../api/instanceApi';
import { createCluster, createReplica, listClusters, listReplicas, retireReplica, getHAStatus, configureHA, requestSwitchover, getReadScaling, configureReadScaling } from '../api/clusterApi';
import type { Cluster, CreateCluster, Replica, HAStatus, HATiming, ReadScaling, ReadScalingConfiguration } from '../api/clusterApi';

const clusters = ref<Cluster[]>([]);
const instances = ref<ManagedInstance[]>([]);
const replicas = ref<Replica[]>([]);
const route = useRoute();
const selectedId = ref(typeof route.query.clusterId === 'string' ? route.query.clusterId : '');
const ha = ref<HAStatus | null>(null);
const scaling = ref<ReadScaling | null>(null);
const editingScaling = ref(false);
const scaleForm = reactive<ReadScalingConfiguration>({ enabled: false, reporterId: '', reporterToken: '', capacityPerReplica: 0, targetP95Millis: 0, outSeconds: 60, inSeconds: 600, cooldownSeconds: 300 });
function editScaling() {
  if (!scaling.value) return;
  const current = scaling.value;
  Object.assign(scaleForm, { enabled: current.enabled, reporterId: current.reporterId ?? '', reporterToken: '', capacityPerReplica: current.capacityPerReplica, targetP95Millis: current.targetP95Millis, outSeconds: current.outSeconds, inSeconds: current.inSeconds, cooldownSeconds: current.cooldownSeconds });
  editingScaling.value = true;
}
async function saveScaling() {
  busy.value = true;
  try {
    await configureReadScaling(selectedId.value, scaleForm);
    scaleForm.reporterToken = '';
    editingScaling.value = false;
    await refresh();
  } catch (failure) { error.value = getApiErrorMessage(failure); }
  finally { busy.value = false; }
}
const metricStale = computed(() => !scaling.value?.sample || Date.now() - Date.parse(scaling.value.sample.end) > 30000);
const editingTiming = ref(false);
const timing = reactive<HATiming>({ intervalMillis: 2000, sqlTimeoutMillis: 1000, freshnessMillis: 6000, failureThreshold: 3, recoveryThreshold: 2 });
function editTiming() {
  if (!ha.value) return;
  for (const key of Object.keys(timing) as (keyof HATiming)[]) timing[key] = ha.value.policy[key];
  editingTiming.value = true;
}
async function saveTiming() {
  if (!ha.value) return;
  busy.value = true;
  try {
    await configureHA(selectedId.value, ha.value.policy.enabled, timing);
    editingTiming.value = false;
    await refresh();
  } catch (failure) { error.value = getApiErrorMessage(failure); }
  finally { busy.value = false; }
}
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
const pendingSwitchover = new Map<string, string>();
let timer: ReturnType<typeof setInterval> | undefined;
let refreshing = false;

async function refresh() {
  if (refreshing) return;
  refreshing = true;
  try {
    clusters.value = await listClusters();
    if (!selectedId.value) {
      selectedId.value = route.query.databaseId
        ? clusters.value.find(item => item.primaryDatabaseId === Number(route.query.databaseId))?.clusterId ?? ''
        : clusters.value[0]?.clusterId ?? '';
    }
    const id = selectedId.value;
    const [rows, status, scale] = id ? await Promise.all([listReplicas(id), getHAStatus(id), getReadScaling(id)]) : [[], null, null];
    if (selectedId.value === id) {
      replicas.value = rows;
      ha.value = status;
      scaling.value = scale;
    }
  } catch (failure) {
    ha.value = null;
    scaling.value = null;
    error.value = getApiErrorMessage(failure);
  } finally {
    refreshing = false;
  }
}

function selectCluster() {
  replicas.value = [];
  ha.value = null;
  scaling.value = null;
  editingScaling.value = false;
  scaleForm.reporterToken = '';
  refresh();
}

async function toggleHA() {
  const id = selectedId.value;
  if (!id || !ha.value) return;
  const enabled = !ha.value.policy.enabled;
  if (enabled) {
    try {
      await ElMessageBox.confirm('장애 관측 후 자동 전환을 요청합니다. 기존 쓰기는 최대 30초 대기하며, 최종 GTID 또는 기존 Primary 차단을 확인하지 못하면 전환하지 않습니다.',
        '자동 HA 활성화', { confirmButtonText: '활성화', cancelButtonText: '취소', type: 'warning' });
    } catch { return; }
  }
  busy.value = true;
  error.value = '';
  try {
    await configureHA(id, enabled);
    await refresh();
  } catch (failure) {
    error.value = getApiErrorMessage(failure);
  } finally {
    busy.value = false;
  }
}

function evidence(value: string | null) {
  if (!value) return '실행 근거 없음';
  try { return JSON.stringify(JSON.parse(value), null, 2); }
  catch { return '실행 근거 형식 확인 필요'; }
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

async function switchPrimary(replica: Replica) {
  const current = cluster.value;
  if (!current) return;
  try {
    await ElMessageBox.confirm(`후보 ${replica.instanceId}로 전환을 요청합니다. 기존 쓰기가 30초 안에 끝나지 않거나 데이터·차단 검증에 실패하면 중단합니다.`,
      '계획 전환', { confirmButtonText: '전환 요청', cancelButtonText: '취소', type: 'warning' });
  } catch { return; }
  busy.value = true;
  error.value = '';
  const key = `${current.clusterId}:${replica.instanceId}:${current.topologyVersion}`;
  const requestId = pendingSwitchover.get(key) ?? crypto.randomUUID();
  pendingSwitchover.set(key, requestId);
  try {
    await requestSwitchover(current.clusterId, requestId, replica.instanceId, current.topologyVersion);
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
const haLabels: Record<string, string> = { UNKNOWN: '관측 미확인', HEALTHY: '정상', SUSPECT: '장애 의심',
  CONFIRMED: '장애 확인', ROUTING_FAILURE: '접속점 장애', REQUESTED: '전환 요청', EXECUTING: '전환 중',
  BLOCKED: '안전 조건 미충족 · 전환 중단', REQUIRES_INSPECTION: '실제 실행 상태 점검 필요',
  SERVICE_RESTORED: '서비스 쓰기 재개', PROTECTED: '보호 복원 완료', DEGRADED: '보호 미복원', PENDING: '확인 대기', PRIMARY: 'Primary' };
const pathLabels: Record<string, string> = { SERVICE: '서비스 접속점', DIRECT: 'Primary 직접 접속', MANAGEMENT: 'Agent 내부 접속' };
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
      <nav class="cluster-actions" aria-label="관련 자산과 복구">
        <router-link :to="`/databases/${cluster.primaryDatabaseId}`">DB #{{ cluster.primaryDatabaseId }} · 관측과 백업</router-link>
        <router-link :to="`/jobs/recovery/${cluster.primaryDatabaseId}`">격리 복구와 검증</router-link>
      </nav>
      <el-card v-if="scaling">
        <template #header><div class="cluster-actions"><strong>읽기 자동 확장 · {{ scaling.enabled ? '활성' : '비활성' }}</strong><el-button :disabled="busy" @click="editScaling">정책 설정</el-button></div></template>
        <p>목표 {{ scaling.target }} · 읽기 가능 {{ scaling.ready }} · 생성·운영 중 {{ scaling.allocated }} / 최대 {{ cluster.maximumReplicas }}</p>
        <el-alert v-if="metricStale" title="신선한 애플리케이션 계측 없음 · 자동 증감 보류" type="warning" :closable="false" />
        <p>{{ scaling.reason }} <router-link v-if="scaling.pendingJobId" :to="`/jobs/${scaling.pendingJobId}`">진행 작업</router-link></p>
        <p v-if="scaling.sample">최근 구간 {{ scaling.sample.end }} · 읽기 접수 {{ scaling.sample.offered }} · 완료 {{ scaling.sample.completed }} · 오류 {{ scaling.sample.errors }} · 진행 중 {{ scaling.sample.inFlight }} · p95 {{ scaling.sample.p95Millis ?? '측정 없음' }} ms</p>
        <p>지정 집계 보고자 {{ scaling.reporterId ?? '미설정' }} · 증설 {{ scaling.outSeconds }}초 / 축소 {{ scaling.inSeconds }}초 / 성공 후 대기 {{ scaling.cooldownSeconds }}초</p>
        <el-form v-if="editingScaling" label-width="180px" @submit.prevent="saveScaling">
          <el-form-item label="자동 증감"><el-switch v-model="scaleForm.enabled" /></el-form-item>
          <el-form-item label="집계 보고자 ID"><el-input v-model="scaleForm.reporterId" maxlength="64" /></el-form-item>
          <el-form-item label="보고 토큰"><el-input v-model="scaleForm.reporterToken" type="password" autocomplete="new-password" placeholder="최초 설정 32자 이상 · 공백이면 기존 값 유지" /></el-form-item>
          <el-form-item label="검증한 노드당 읽기/초"><el-input-number v-model="scaleForm.capacityPerReplica" :min="0.01" /></el-form-item>
          <el-form-item label="목표 p95 (ms)"><el-input-number v-model="scaleForm.targetP95Millis" :min="0.01" /></el-form-item>
          <el-form-item label="증설 판단 창 (초)"><el-input-number v-model="scaleForm.outSeconds" :min="60" :max="3600" /></el-form-item>
          <el-form-item label="축소 판단 창 (초)"><el-input-number v-model="scaleForm.inSeconds" :min="600" :max="86400" /></el-form-item>
          <el-form-item label="성공 후 대기 (초)"><el-input-number v-model="scaleForm.cooldownSeconds" :min="300" :max="86400" /></el-form-item>
          <p>정책 저장 시 판단 창을 초기화합니다. 전체 읽기 전용 요청을 보고하는 계측기를 먼저 연결하세요. Primary 조회와 쓰기는 제외합니다. 사본 생성은 기존 seed 절차를 사용하여 쓰기를 최대 30초 일시 중지할 수 있으며, 제한을 넘으면 생성을 중단합니다.</p>
          <el-button type="primary" native-type="submit" :loading="busy">저장</el-button>
          <el-button @click="editingScaling = false; scaleForm.reporterToken = ''">취소</el-button>
        </el-form>
      </el-card>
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
      <el-card v-if="ha" shadow="never">
        <template #header><div class="cluster-actions"><strong>장애 관측과 자동 HA</strong>
          <el-button :disabled="busy" @click="editTiming">관측 조건 설정</el-button>
          <el-button :disabled="busy" @click="toggleHA">{{ ha.policy.enabled ? '자동 HA 끄기' : '자동 HA 켜기' }}</el-button>
        </div></template>
        <el-dialog v-model="editingTiming" title="HA 관측 조건" width="440px">
          <el-form label-position="top" @submit.prevent="saveTiming">
            <el-form-item label="관측 주기 (밀리초)"><el-input-number v-model="timing.intervalMillis" :min="1000" :step="1000" /></el-form-item>
            <el-form-item label="SQL 제한 시간 (밀리초, 관측 주기보다 짧게)"><el-input-number v-model="timing.sqlTimeoutMillis" :min="1" :max="10000" :step="100" /></el-form-item>
            <el-form-item label="관측 유효 시간 (밀리초, 관측 주기보다 길게)"><el-input-number v-model="timing.freshnessMillis" :min="1001" :step="1000" /></el-form-item>
            <el-form-item label="장애 판정 연속 실패 횟수"><el-input-number v-model="timing.failureThreshold" :min="1" :max="64" /></el-form-item>
            <el-form-item label="정상화 판정 연속 성공 횟수"><el-input-number v-model="timing.recoveryThreshold" :min="1" :max="64" /></el-form-item>
            <p>변경하면 새 정책 버전으로 관측을 다시 모읍니다.</p>
            <el-button native-type="submit" type="primary" :loading="busy">저장</el-button>
          </el-form>
        </el-dialog>
        <p>주기 {{ ha.policy.intervalMillis }}ms · SQL 제한 {{ ha.policy.sqlTimeoutMillis }}ms · 유효 시간 {{ ha.policy.freshnessMillis }}ms · 실패 {{ ha.policy.failureThreshold }}회 / 정상 {{ ha.policy.recoveryThreshold }}회</p>
        <p>자동 전환 {{ ha.policy.enabled ? '활성' : '비활성' }} · 정책 버전 {{ ha.policy.version }}</p>
        <p>{{ haLabels[ha.assessment.state] ?? ha.assessment.state }} · {{ ha.assessment.reason }}</p>
        <p v-for="(path, name) in ha.paths" :key="name">{{ pathLabels[name] ?? name }} · {{ path.known ? `연속 실패 ${path.failures}회 / 정상 ${path.successes}회` : '신선한 관측 미확인' }}</p>
        <p>전체 시도 {{ ha.statistics.attempts }} · 서비스 재개 {{ ha.statistics.serviceRestored }} · 전환 중단 {{ ha.statistics.blocked }} · 점검 필요 {{ ha.statistics.requiresInspection }} · 진행 중 {{ ha.statistics.inProgress }}</p>
        <p>기존 쓰기 트랜잭션은 최대 30초 기다립니다. 초과하면 연결 강제 종료·롤백 없이 전환을 중단합니다.</p>
        <p>전환 중단은 서비스 복구 성공이 아닙니다. 쓰기 재개와 백업·Replica 보호 복원은 별도로 확인하세요.</p>
        <details v-if="ha.incidents.length">
          <summary>장애 사건 {{ ha.incidents.length }}건 · 관측과 작업 연결</summary>
          <ul><li v-for="incident in ha.incidents" :key="incident.id">
            {{ incident.reason }} · {{ haLabels[incident.state] ?? incident.state }}
            <router-link v-if="incident.jobId" :to="`/jobs/${incident.jobId}`">Job #{{ incident.jobId }}</router-link>
            <span v-else>전환 작업 없음</span>
          </li></ul>
        </details>
        <el-table :data="ha.transitions" empty-text="전환 이력이 없습니다">
          <el-table-column label="작업 / 시작" min-width="170"><template #default="{ row }"><router-link :to="`/jobs/${row.jobId}`">Job #{{ row.jobId }}</router-link><p>{{ row.createdAt }}</p></template></el-table-column>
          <el-table-column label="전환 상태" min-width="200"><template #default="{ row }">{{ haLabels[row.state] ?? row.state }}<p>{{ row.reason }}</p></template></el-table-column>
          <el-table-column label="서비스 / 보호" min-width="160"><template #default="{ row }">{{ row.serviceRestored ? '쓰기 재개 확인' : '쓰기 재개 미확인' }}<p>{{ haLabels[row.protectionState] ?? row.protectionState }}</p><p>{{ row.protectionReason }}</p><router-link v-if="row.protectionBackupJobId" :to="`/jobs/${row.protectionBackupJobId}`">백업 Job #{{ row.protectionBackupJobId }}</router-link></template></el-table-column>
          <el-table-column type="expand"><template #default="{ row }"><div class="evidence">
            <p>원본 {{ row.sourceInstanceId }} → 후보 {{ row.targetInstanceId }}</p>
            <p>토폴로지 {{ row.topologyVersion }} · 정책 {{ row.policyVersion }} · 외부 변경 {{ row.mutationStarted ? '시작됨' : '시작 전' }}</p>
            <pre>{{ evidence(row.evidenceJson) }}</pre>
          </div></template></el-table-column>
        </el-table>
        <p>최근 전환 최대 30건을 표시합니다.</p>
      </el-card>
      <el-table :data="replicas" empty-text="Replica를 추가하면 생성·동기화 결과가 표시됩니다">
        <el-table-column label="사본 / 작업" min-width="180"><template #default="{ row }">
          <span>{{ row.instanceId }}</span><br><router-link :to="`/jobs/${row.retireJobId ?? row.jobId}`">Job #{{ row.retireJobId ?? row.jobId }}</router-link>
        </template></el-table-column>
        <el-table-column label="상태" min-width="180"><template #default="{ row }">{{ labels[row.state] ?? haLabels[row.state] ?? row.state }}<p v-if="row.reason">{{ row.reason }}</p></template></el-table-column>
        <el-table-column label="관측" min-width="180"><template #default="{ row }">{{ row.observedAt ?? '관측 전' }}<br>Lag {{ row.observation.lagSeconds ?? '미확인' }}초<br>읽기 조건 {{ row.eligible ? '충족' : '미충족' }}<br>라우팅 {{ routingLabels[row.routingState] ?? row.routingState }}</template></el-table-column>
        <el-table-column label="UUID / 볼륨" min-width="180"><template #default="{ row }">{{ row.serverUuid ?? '생성 전' }}<br>{{ row.volumeId }}</template></el-table-column>
        <el-table-column label="운영 요청" width="170"><template #default="{ row }">
          <el-button :disabled="busy || !row.eligible || row.state !== 'READY'" @click="switchPrimary(row)">Primary 전환</el-button><el-button :disabled="busy || row.state !== 'READY' || readyCount <= cluster.minimumReplicas" @click="retire(row)">연결 배출 후 정리</el-button></template></el-table-column>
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
