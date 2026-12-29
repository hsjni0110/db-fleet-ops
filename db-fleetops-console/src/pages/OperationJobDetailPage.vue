<script setup lang="ts">
import { http } from "../api/http";
import FieldHelp from "../components/FieldHelp.vue";
import { operationalLabel } from "../labels";
import { computed, ref, watch, onUnmounted } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { Back, Refresh } from "@element-plus/icons-vue";

import {
  getApiErrorMessage,
  getOperationJob,
  getRestoreVerificationByJobId,
} from "../api";
import {
  getBackupBinlogPosition,
  type BackupBinlogPosition,
} from "../api/operationJobApi";
import OperationJobStatusTag from "../components/OperationJobStatusTag.vue";

import type {
  OperationJobResponse,
  RestoreVerificationResponse,
} from "../types";

const route = useRoute();
const router = useRouter();

const jobId = computed(() => String(route.params.jobId));
const job = ref<OperationJobResponse | null>(null);
const loading = ref(false);
const structuredResult = computed<Record<string, unknown> | null>(() => {
  try {
    const result = JSON.parse(job.value?.resultMessage ?? "");
    return result && typeof result === "object" && !Array.isArray(result)
      ? result
      : null;
  } catch {
    return null;
  }
});
const resultSummary = computed(() => {
  if (job.value?.status === "SUCCEEDED") {
    return job.value.jobType === "BACKUP" &&
      structuredResult.value?.technicalStatus === "VERIFIED"
      ? "백업 생성과 임시 DB 복원 검증을 완료했습니다."
      : "작업을 완료했습니다.";
  }
  const message =
    structuredResult.value?.errorMessage ?? structuredResult.value?.message;
  return typeof message === "string" ? message : "아래 원본 결과를 확인하세요.";
});
const safetyError = ref("");
let loadAttempt = 0;
onUnmounted(() => {
  loadAttempt++;
});
const safety = ref<
  Array<{
    taskId: number;
    status: string;
    cancellationRequested: boolean;
    reason: string | null;
    errorCode: string | null;
    reservationHeld: boolean;
  }>
>([]);
async function requestCancellation() {
  try {
    await http.post(`/api/v1/jobs/${jobId.value}/safety/cancel`);
    await loadJob();
  } catch (error) {
    ElMessage.error(getApiErrorMessage(error));
  }
}
const errorMessage = ref<string | null>(null);
const backupPosition = ref<BackupBinlogPosition | null>(null);
const backupPositionError = ref(false);
const verification = ref<RestoreVerificationResponse | null>(null);
const verificationError = ref<string | null>(null);

function formatNullable(value?: string | number | null) {
  if (value === null || value === undefined || value === "") {
    return "-";
  }

  return String(value);
}

function formatDateTime(value?: string | null) {
  if (!value) {
    return "-";
  }

  return value.replace("T", " ").slice(0, 19);
}

async function loadJob() {
  const attempt = ++loadAttempt;
  const requestedId = jobId.value;
  job.value = null;
  safety.value = [];
  safetyError.value = "";
  loading.value = true;
  errorMessage.value = null;
  backupPosition.value = null;
  backupPositionError.value = false;
  verification.value = null;
  verificationError.value = null;

  try {
    const fetchedJob = await getOperationJob(requestedId);
    if (attempt !== loadAttempt) return;
    job.value = fetchedJob;
    try {
      const taskResponse = await http.get(`/api/v1/jobs/${requestedId}/safety`);
      if (attempt !== loadAttempt) return;
      safety.value = taskResponse.data;
    } catch (failure) {
      if (attempt !== loadAttempt) return;
      safetyError.value = getApiErrorMessage(failure);
    }
    if (job.value.jobType === "BACKUP") {
      try {
        const position = await getBackupBinlogPosition(requestedId);
        if (attempt !== loadAttempt) return;
        backupPosition.value = position;
      } catch {
        if (attempt !== loadAttempt) return;
        backupPositionError.value = true;
      }
      try {
        const result = await getRestoreVerificationByJobId(Number(requestedId));
        if (attempt !== loadAttempt) return;
        verification.value = result;
      } catch (error) {
        if (attempt !== loadAttempt) return;
        verificationError.value = getApiErrorMessage(error);
      }
    }
  } catch (error) {
    if (attempt !== loadAttempt) return;
    errorMessage.value = getApiErrorMessage(error);
    ElMessage.error("작업 상세 정보를 불러오지 못했습니다.");
  } finally {
    if (attempt === loadAttempt) loading.value = false;
  }
}

function goBack() {
  router.push("/jobs/history");
}

watch(jobId, loadJob, { immediate: true });
</script>

<template>
  <section class="job-detail" v-loading="loading">
    <header class="detail-header">
      <h2>작업 #{{ jobId }}</h2>
      <div>
        <el-button :icon="Back" @click="goBack">작업 이력</el-button
        ><el-button :icon="Refresh" :loading="loading" @click="loadJob"
          >새로고침</el-button
        >
      </div>
    </header>
    <el-alert
      v-if="errorMessage"
      :title="errorMessage"
      type="error"
      :closable="false"
    />
    <template v-if="job">
      <section class="result-panel" aria-label="작업 결과">
        <div class="result-header">
          <h3>결과</h3>
          <OperationJobStatusTag :status="job.status" /><strong>{{
            operationalLabel(job.jobType)
          }}</strong
          ><RouterLink
            v-if="job.targetDatabaseId"
            :to="`/databases/${job.targetDatabaseId}`"
            >DB #{{ job.targetDatabaseId }}</RouterLink
          >
        </div>
        <p v-if="job.resultCode" class="result-code">{{ job.resultCode }}</p>
        <template v-if="structuredResult">
          <p>{{ resultSummary }}</p>
          <details>
            <summary>원본 결과</summary>
            <pre class="diagnostic-output">{{
              JSON.stringify(structuredResult, null, 2)
            }}</pre>
          </details>
        </template>
        <pre v-else-if="job.resultMessage" class="diagnostic-output">{{
          job.resultMessage
        }}</pre>
        <p v-else>
          {{
            ["QUEUED", "RUNNING"].includes(job.status)
              ? "작업 진행 중 · 결과 수신 대기"
              : "결과 메시지가 없습니다."
          }}
        </p>
        <p
          v-if="
            job.resultCode === 'TASK_EXECUTION_UNKNOWN' ||
            job.resultCode === 'TASK_LEASE_EXPIRED'
          "
        >
          실제 DB 작업의 종료 여부가 확인되지 않았습니다. 재실행 전에 Agent와
          대상 DB 상태를 확인하세요.
        </p>
      </section>
      <section v-if="job.jobType === 'BACKUP'" class="detail-panel">
        <h3>
          백업 복원 검증
          <FieldHelp
            label="백업 복원 검증"
            text="덤프를 임시 DB에 복원해 검사한 결과입니다. Agent 작업 처리 성공과 검증 통과는 다릅니다. 특정 시점까지 Binlog를 재생하는 PITR 검증은 별도입니다."
          />
        </h3>
        <el-alert
          v-if="verificationError"
          :title="verificationError"
          type="error"
          :closable="false"
        />
        <el-descriptions v-if="verification" :column="2" border>
          <el-descriptions-item label="복원 검증 결과">{{
            operationalLabel(
              verification.technicalStatus ?? verification.status,
            )
          }}</el-descriptions-item>
          <el-descriptions-item label="업무 규칙 검증">{{
            operationalLabel(
              verification.businessVerification?.status ?? "NOT_APPLIED",
            )
          }}</el-descriptions-item>
          <el-descriptions-item label="검사한 행 수">{{
            verification.errorCode
              ? "검증 미완료"
              : verification.totalRowCount.toLocaleString()
          }}</el-descriptions-item>
          <el-descriptions-item label="검증 기준">{{
            verification.businessVerification?.profileKey ?? "미지정"
          }}</el-descriptions-item>
          <el-descriptions-item label="백업 파일" :span="2"
            ><code>{{ verification.backupFile }}</code></el-descriptions-item
          >
          <el-descriptions-item :span="2"
            ><template #label
              >Binlog 시작 위치
              <FieldHelp
                label="Binlog 시작 위치"
                text="백업 스냅숏 이후 변경을 재생할 Binlog 파일과 바이트 위치입니다. 백업 복원 검증 통과 여부와는 별개입니다." /></template
            ><code v-if="backupPosition"
              >{{ backupPosition.file }} · {{ backupPosition.position }}</code
            ><span v-else>{{
              backupPositionError ? "조회 실패" : "미기록"
            }}</span></el-descriptions-item
          >
        </el-descriptions>
        <el-table
          v-if="verification?.businessVerification?.ruleResults.length"
          :data="verification.businessVerification.ruleResults"
        >
          <el-table-column prop="ruleName" label="업무 규칙" /><el-table-column
            label="결과"
            ><template #default="{ row }">{{
              operationalLabel(row.status)
            }}</template></el-table-column
          ><el-table-column
            prop="violationCount"
            label="위반 건수"
          /><el-table-column prop="durationMillis" label="소요 시간 (ms)" />
        </el-table>
      </section>
      <section class="detail-panel">
        <h3>실행 정보</h3>
        <el-descriptions :column="2" border>
          <el-descriptions-item label="요청자">{{
            job.requestedBy
          }}</el-descriptions-item
          ><el-descriptions-item label="재시도"
            >{{ job.retryCount }} /
            {{ job.maxRetryCount }}</el-descriptions-item
          >
          <el-descriptions-item label="등록 시각">{{
            formatDateTime(job.createdAt)
          }}</el-descriptions-item
          ><el-descriptions-item label="실행 가능 시각">{{
            formatDateTime(job.availableAt)
          }}</el-descriptions-item>
          <el-descriptions-item label="시작 시각">{{
            formatDateTime(job.startedAt)
          }}</el-descriptions-item
          ><el-descriptions-item label="종료 시각">{{
            formatDateTime(job.finishedAt)
          }}</el-descriptions-item>
        </el-descriptions>
      </section>
      <details class="detail-panel">
        <summary>Task 실행 상세</summary>
        <el-alert
          v-if="safetyError"
          :title="safetyError"
          type="error"
          :closable="false"
        />
        <p>
          Agent 처리 결과
          <FieldHelp
            label="Agent 처리 결과"
            text="Task는 Agent가 실행하는 개별 단계입니다. 처리 성공은 결과 보고까지 완료했다는 뜻이며, 복원 검증 결과가 실패이면 전체 백업 Job은 실패합니다."
          />
        </p>
        <el-table :data="safety" empty-text="Task 실행 기록 없음">
          <el-table-column prop="taskId" label="Task ID" /><el-table-column
            label="처리 결과"
            ><template #default="{ row }">{{
              operationalLabel(row.status)
            }}</template></el-table-column
          >
          <el-table-column label="취소 요청"
            ><template #default="{ row }">{{
              row.cancellationRequested ? "요청됨" : "없음"
            }}</template></el-table-column
          >
          <el-table-column
            ><template #header
              >자원 예약
              <FieldHelp
                label="자원 예약"
                text="작업에 할당한 호스트 자원 예산을 유지하는지 나타냅니다. 실행 결과가 미확정이면 자원이 아직 사용 중일 수 있어 예약을 유지합니다." /></template
            ><template #default="{ row }">{{
              row.reservationHeld ? "유지 중" : "없음"
            }}</template></el-table-column
          >
          <el-table-column prop="reason" label="오류·확인 사유" />
        </el-table>
        <el-button
          v-if="
            safety.some((t) => t.status === 'RUNNING' || t.status === 'QUEUED')
          "
          @click="requestCancellation"
          >취소 요청</el-button
        >
        <h3>
          실행 Lease
          <FieldHelp
            label="실행 Lease"
            text="동일 작업의 중복 실행을 제어하기 위해 일정 시간 부여하는 실행 권한입니다. 만료가 실제 DB 작업 종료를 뜻하지는 않습니다."
          />
        </h3>
        <el-descriptions :column="2" border
          ><el-descriptions-item label="Lease 보유자">{{
            formatNullable(job.leaseOwner)
          }}</el-descriptions-item
          ><el-descriptions-item label="Lease 만료 시각">{{
            formatDateTime(job.leaseUntil)
          }}</el-descriptions-item></el-descriptions
        >
      </details>
    </template>
  </section>
</template>
<style scoped>
.job-detail {
  display: grid;
  gap: 20px;
}
.detail-header,
.result-header {
  display: flex;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.detail-header {
  justify-content: space-between;
}
h2 {
  margin: 0;
  font-size: 20px;
}
h3 {
  margin: 0 0 16px;
  font-size: 16px;
}
.result-header h3 {
  margin: 0;
}
.result-panel,
.detail-panel {
  background: #fff;
  border: 1px solid #ddd;
  border-radius: 10px;
  padding: 24px;
  min-width: 0;
}
.result-code {
  font: 12px monospace;
  color: #666;
}
.diagnostic-output {
  margin: 12px 0 0;
  padding: 16px;
  background: #f7f7f7;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font: 13px/1.7 monospace;
  max-height: 420px;
  overflow: auto;
}
code {
  overflow-wrap: anywhere;
}
summary {
  cursor: pointer;
  font-weight: 600;
}
details h3 {
  margin-top: 24px;
}
</style>
