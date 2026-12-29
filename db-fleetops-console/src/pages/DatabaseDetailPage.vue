<script setup lang="ts">
import { computed, ref, watch, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { Back, CircleCheckFilled, Refresh } from "@element-plus/icons-vue";
import DataProtectionPanel from "../components/DataProtectionPanel.vue";
import { operationalLabel } from "../labels";
import { http } from "../api/http";
import {
  getConnectionSummary,
  connectBusinessVerificationProfile,
  getBusinessVerificationProfiles,
  getDatabaseInstance,
  getDatabaseSessions,
  getDatabaseUptime,
  getDatabaseVersion,
  runDatabaseHealthCheck,
  getApiErrorMessage,
} from "../api";
import type {
  ConnectionSummaryResponse,
  DatabaseInstanceResponse,
  DatabaseSessionResponse,
  DatabaseUptimeResponse,
  DatabaseVersionResponse,
  InventoryHealthCheckResponse,
  BusinessVerificationProfileResponse,
} from "../types";
const route = useRoute();
const router = useRouter();
const databaseId = computed(() => Number(route.params.databaseId));
const activeTab = ref("basic");
const database = ref<DatabaseInstanceResponse | null>(null);
const health = ref<InventoryHealthCheckResponse | null>(null);
const version = ref<DatabaseVersionResponse | null>(null);
const uptime = ref<DatabaseUptimeResponse | null>(null);
const connections = ref<ConnectionSummaryResponse | null>(null);
const sessions = ref<DatabaseSessionResponse[]>([]);
const businessProfiles = ref<BusinessVerificationProfileResponse[]>([]);
const selectedBusinessProfileKey = ref("");
const savingBusinessProfile = ref(false);
const loadingOverview = ref(false);
const loadingHealth = ref(false);
const loadingDiagnostics = ref(false);
const loadingSessions = ref(false);
const overviewError = ref("");
const diagnosticsError = ref("");
const sessionsError = ref("");
const topology = ref<{
  instanceId: string | null;
  hostId: string | null;
  observerHostId: string | null;
  ownership: string;
  serverUuid: string | null;
  status: string;
  observedAt: string | null;
} | null>(null);
const topologyError = ref(false);
let generation = 0;
onUnmounted(() => {
  generation++;
});
function formatNullable(value: unknown) {
  return value == null || value === "" ? "—" : String(value);
}
function formatSeconds(seconds?: number | null) {
  return seconds == null ? "—" : `${seconds.toLocaleString()}초`;
}
function getHealthTagType(status?: string) {
  return status === "HEALTHY" || status === "UP"
    ? "success"
    : status === "DOWN" || status === "ERROR"
      ? "danger"
      : "info";
}
async function loadOverview() {
  const current = generation;
  loadingOverview.value = true;
  overviewError.value = "";
  try {
    const result = await getDatabaseInstance(databaseId.value);
    if (current !== generation) return;
    database.value = result;
    selectedBusinessProfileKey.value =
      result.businessVerificationProfileKey ?? "";
  } catch (error) {
    if (current === generation) overviewError.value = getApiErrorMessage(error);
  } finally {
    if (current === generation) loadingOverview.value = false;
  }
}
async function loadBasicDiagnostics() {
  const current = generation;
  loadingDiagnostics.value = true;
  diagnosticsError.value = "";
  topologyError.value = false;
  const id = databaseId.value;
  const results = await Promise.allSettled([
    getDatabaseVersion(id),
    getDatabaseUptime(id),
    getConnectionSummary(id),
    http.get(`/api/v1/database-instances/${id}/topology`),
  ]);
  if (current !== generation) return;
  const [v, u, c, t] = results;
  version.value = v.status === "fulfilled" ? v.value : null;
  uptime.value = u.status === "fulfilled" ? u.value : null;
  connections.value = c.status === "fulfilled" ? c.value : null;
  topology.value = t.status === "fulfilled" ? t.value.data : null;
  topologyError.value = t.status === "rejected";
  diagnosticsError.value = results
    .filter((r) => r.status === "rejected")
    .map((r) => getApiErrorMessage((r as PromiseRejectedResult).reason))
    .join(" · ");
  loadingDiagnostics.value = false;
}
async function loadSessions() {
  const current = generation;
  loadingSessions.value = true;
  sessionsError.value = "";
  try {
    const result = await getDatabaseSessions(databaseId.value);
    if (current === generation) sessions.value = result;
  } catch (error) {
    if (current === generation) {
      sessions.value = [];
      sessionsError.value = getApiErrorMessage(error);
    }
  } finally {
    if (current === generation) loadingSessions.value = false;
  }
}
async function runHealthCheck() {
  const current = generation;
  loadingHealth.value = true;
  try {
    const result = await runDatabaseHealthCheck(databaseId.value);
    if (current === generation) health.value = result;
  } catch (error) {
    if (current === generation) ElMessage.error(getApiErrorMessage(error));
  } finally {
    if (current === generation) loadingHealth.value = false;
  }
}
async function loadBusinessProfiles() {
  const current = generation;
  try {
    const result = await getBusinessVerificationProfiles();
    if (current === generation) businessProfiles.value = result;
  } catch (error) {
    if (current === generation) ElMessage.error(getApiErrorMessage(error));
  }
}
async function saveBusinessProfile() {
  const current = generation;
  savingBusinessProfile.value = true;
  try {
    const result = await connectBusinessVerificationProfile(
      databaseId.value,
      selectedBusinessProfileKey.value || null,
    );
    if (current === generation) {
      database.value = result;
      ElMessage.success("검증 기준을 저장했습니다.");
    }
  } catch (error) {
    if (current === generation) ElMessage.error(getApiErrorMessage(error));
  } finally {
    if (current === generation) savingBusinessProfile.value = false;
  }
}
function loadTab() {
  if (activeTab.value === "server") return loadBasicDiagnostics();
  if (activeTab.value === "sessions") return loadSessions();
  if (activeTab.value === "backup") return loadBusinessProfiles();
}
async function refreshAll() {
  await Promise.allSettled([loadOverview(), loadTab()]);
}
function goBack() {
  void router.push("/databases");
}
watch(activeTab, loadTab);
watch(
  databaseId,
  () => {
    generation++;
    activeTab.value = "basic";
    database.value = null;
    health.value = null;
    version.value = null;
    uptime.value = null;
    connections.value = null;
    sessions.value = [];
    topology.value = null;
    loadingHealth.value = false;
    loadingDiagnostics.value = false;
    loadingSessions.value = false;
    savingBusinessProfile.value = false;
    void loadOverview();
  },
  { immediate: true },
);
</script>

<template>
  <section class="page-stack">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <div>
            <span>데이터베이스 상세</span>
          </div>

          <div class="card-actions">
            <el-button :icon="Back" @click="goBack"> 목록 </el-button>

            <el-button :icon="Refresh" @click="refreshAll">
              새로고침
            </el-button>

            <el-button
              type="success"
              :icon="CircleCheckFilled"
              :loading="loadingHealth"
              @click="runHealthCheck"
            >
              연결 점검
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="overviewError"
        type="error"
        show-icon
        :closable="false"
        class="page-alert"
      >
        <template #title>데이터베이스 상세 조회 실패</template>
        <p>{{ overviewError }}</p>
      </el-alert>
    </el-card>

    <el-tabs v-model="activeTab" class="detail-tabs">
      <el-tab-pane label="기본정보" name="basic">
        <div class="tab-toolbar">
          <h3>기본 정보</h3>
        </div>

        <el-descriptions :column="2" border>
          <el-descriptions-item label="이름">{{
            database?.name ?? "—"
          }}</el-descriptions-item>
          <el-descriptions-item label="엔진">{{
            operationalLabel(database?.engine)
          }}</el-descriptions-item>
          <el-descriptions-item label="데이터베이스">{{
            database?.databaseName ?? "—"
          }}</el-descriptions-item>
          <el-descriptions-item label="환경">{{
            operationalLabel(database?.environment)
          }}</el-descriptions-item>
          <el-descriptions-item label="등록 상태">{{
            operationalLabel(database?.status)
          }}</el-descriptions-item>
          <el-descriptions-item label="Agent ID">{{
            database?.assignedAgentId ?? "미지정"
          }}</el-descriptions-item>

          <el-descriptions-item label="서비스 이름">
            {{ formatNullable(database?.serviceName) }}
          </el-descriptions-item>

          <el-descriptions-item label="담당자">
            {{ formatNullable(database?.owner) }}
          </el-descriptions-item>

          <el-descriptions-item label="설명" :span="2">
            {{ formatNullable(database?.description) }}
          </el-descriptions-item>

          <el-descriptions-item label="최근 연결 상태">
            <el-tag :type="getHealthTagType(health?.status)" effect="light">
              {{ operationalLabel(health?.status ?? "미점검") }}
            </el-tag>
          </el-descriptions-item>

          <el-descriptions-item label="응답 시간">
            {{ health?.responseTimeMs ?? "-" }}ms
          </el-descriptions-item>

          <el-descriptions-item label="점검 메시지" :span="2">
            {{ health?.message ?? "연결 점검 필요" }}
          </el-descriptions-item>
        </el-descriptions>
      </el-tab-pane>

      <el-tab-pane label="연결/서버 정보" name="server">
        <el-descriptions :column="2" border>
          <el-descriptions-item label="호스트">{{
            database?.host ?? "—"
          }}</el-descriptions-item>
          <el-descriptions-item label="포트">{{
            database?.port ?? "—"
          }}</el-descriptions-item>
        </el-descriptions>
        <el-descriptions :column="2" border>
          <el-descriptions-item label="인스턴스 ID">{{
            topology?.instanceId ?? "관측 대기"
          }}</el-descriptions-item>
          <el-descriptions-item label="소유권">{{
            topology?.ownership === "EXTERNAL"
              ? "외부 등록 · 자동 변경 권한 없음"
              : (topology?.ownership ?? "미확인")
          }}</el-descriptions-item>
          <el-descriptions-item label="실제 서버 UUID">{{
            topology?.serverUuid ?? "미확인"
          }}</el-descriptions-item>
          <el-descriptions-item label="DB 호스트 ID">{{
            topology?.hostId ?? "외부 DB · 미확인"
          }}</el-descriptions-item>
          <el-descriptions-item label="관측 호스트 ID">{{
            topology?.observerHostId ?? "관측 대기"
          }}</el-descriptions-item>
          <el-descriptions-item label="DB 관측 상태">{{
            topologyError
              ? "조회 실패 · 상태 미확인"
              : topology?.status === "UP"
                ? "SQL 응답 정상"
                : topology?.status === "DOWN"
                  ? "SQL 관측 실패"
                  : "관측 만료 또는 미수신"
          }}</el-descriptions-item>
          <el-descriptions-item label="마지막 관측">{{
            topology?.observedAt ?? "없음"
          }}</el-descriptions-item>
        </el-descriptions>

        <div class="tab-toolbar">
          <h3>연결 및 서버 진단</h3>

          <el-button
            size="small"
            :icon="Refresh"
            :loading="loadingDiagnostics"
            @click="loadBasicDiagnostics"
          >
            새로고침
          </el-button>
        </div>

        <el-alert
          v-if="diagnosticsError"
          type="error"
          show-icon
          :closable="false"
          class="page-alert"
        >
          <template #title>서버 진단 조회 실패</template>
          <p>{{ diagnosticsError }}</p>
        </el-alert>

        <div v-loading="loadingDiagnostics" class="metric-grid">
          <div class="metric-card">
            <span class="metric-label">버전</span>
            <strong>{{ version?.version ?? "-" }}</strong>
            <small>{{
              operationalLabel(version?.engine ?? database?.engine)
            }}</small>
          </div>

          <div class="metric-card">
            <span class="metric-label">가동 시간</span>
            <strong>{{ formatSeconds(uptime?.uptimeSeconds) }}</strong>
            <small>{{ uptime?.uptimeSeconds ?? "-" }} 초</small>
          </div>

          <div class="metric-card">
            <span class="metric-label">현재 연결 수</span>
            <strong>{{ connections?.currentConnections ?? "-" }}</strong>
            <small
              >실행 중 {{ connections?.runningConnections ?? "—" }}개</small
            >
          </div>

          <div class="metric-card">
            <span class="metric-label">연결 사용률</span>
            <strong>{{ connections?.usagePercent ?? "-" }}%</strong>
            <small>최대 {{ connections?.maxConnections ?? "-" }}</small>
          </div>
        </div>
      </el-tab-pane>

      <el-tab-pane label="세션" name="sessions">
        <div class="tab-toolbar">
          <h3>세션</h3>

          <el-button
            size="small"
            :icon="Refresh"
            :loading="loadingSessions"
            @click="loadSessions"
          >
            새로고침
          </el-button>
        </div>

        <el-alert
          v-if="sessionsError"
          type="error"
          show-icon
          :closable="false"
          class="page-alert"
        >
          <template #title>세션 조회 실패</template>
          <p>{{ sessionsError }}</p>
        </el-alert>

        <el-table
          scrollbar-tabindex="0"
          v-loading="loadingSessions"
          :data="sessions"
          border
          stripe
          empty-text="조회된 세션 없음"
        >
          <el-table-column prop="processId" label="프로세스 번호" width="120" />
          <el-table-column prop="user" label="사용자" width="150" />
          <el-table-column prop="host" label="호스트" min-width="180" />
          <el-table-column
            prop="databaseName"
            label="데이터베이스"
            width="150"
          />
          <el-table-column prop="command" label="명령" width="130" />
          <el-table-column prop="timeSeconds" label="경과 시간" width="110">
            <template #default="{ row }">
              {{ formatSeconds(row.timeSeconds) }}
            </template>
          </el-table-column>
          <el-table-column prop="state" label="상태" min-width="180" />
          <el-table-column
            prop="queryPreview"
            label="쿼리"
            min-width="320"
            show-overflow-tooltip
          />
        </el-table>
      </el-tab-pane>

      <el-tab-pane label="백업 설정" name="backup">
        <template v-if="activeTab === 'backup'">
          <DataProtectionPanel :key="databaseId" :database-id="databaseId" />
          <el-descriptions :column="1" border>
            <el-descriptions-item label="업무 검증 기준" :span="2">
              <div class="card-actions">
                <el-select
                  v-model="selectedBusinessProfileKey"
                  :empty-values="[null, undefined]"
                  class="full-width"
                >
                  <el-option label="백업 복원 검사만 적용" value="" />
                  <el-option
                    v-for="profile in businessProfiles"
                    :key="profile.key"
                    :label="`${profile.name} (규칙 ${profile.ruleCount}개)`"
                    :value="profile.key"
                    :disabled="profile.engine !== database?.engine"
                  />
                </el-select>
                <el-button
                  type="primary"
                  :loading="savingBusinessProfile"
                  @click="saveBusinessProfile"
                >
                  검증 기준 저장
                </el-button>
              </div>
            </el-descriptions-item>
          </el-descriptions>
        </template>
      </el-tab-pane>
    </el-tabs>
  </section>
</template>
