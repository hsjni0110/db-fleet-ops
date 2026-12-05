<script setup lang="ts">
import FieldHelp from "../components/FieldHelp.vue";
import { operationalLabel } from "../labels";
import { computed, onMounted, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { Back, Refresh } from "@element-plus/icons-vue";

import { getApiErrorMessage, getOperationJob, getRestoreVerificationByJobId } from "../api";
import { getBackupBinlogPosition, type BackupBinlogPosition } from "../api/operationJobApi";
import OperationJobStatusTag from "../components/OperationJobStatusTag.vue";

import type { OperationJobResponse, RestoreVerificationResponse } from "../types";

const route = useRoute();
const router = useRouter();

const jobId = computed(() => String(route.params.jobId));
const job = ref<OperationJobResponse | null>(null);
const loading = ref(false);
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

  return value.replace("T", " ");
}

async function loadJob() {
  loading.value = true;
  errorMessage.value = null;
  backupPosition.value = null;
  backupPositionError.value = false;
  verification.value = null;
  verificationError.value = null;

  try {
    job.value = await getOperationJob(jobId.value);
    if (job.value.jobType === "BACKUP") {
      try {
        backupPosition.value = await getBackupBinlogPosition(jobId.value);
      } catch {
        backupPositionError.value = true;
      }
      try {
        verification.value = await getRestoreVerificationByJobId(Number(jobId.value));
      } catch (error) {
        verificationError.value = getApiErrorMessage(error);
      }
    }
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
    ElMessage.error("작업 상세 정보를 불러오지 못했습니다.");
  } finally {
    loading.value = false;
  }
}

function goBack() {
  router.push("/jobs");
}

onMounted(() => {
  loadJob();
});
</script>

<template>
  <section class="page-stack">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <div>
            <span>운영 작업 상세 #{{ jobId }}</span>
          </div>

          <div class="card-actions">
            <el-button :icon="Back" @click="goBack">작업 목록</el-button>
            <el-button :icon="Refresh" :loading="loading" @click="loadJob">
              새로고침
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="errorMessage"
        type="error"
        show-icon
        :closable="false"
        class="page-alert"
      >
        <template #title>작업 상세 조회 실패</template>
        <p>{{ errorMessage }}</p>
      </el-alert>

      <div v-loading="loading">
        <template v-if="job">
          <div class="detail-summary-grid">
            <div class="summary-tile">
              <span class="summary-label">상태</span>
              <strong>
                <OperationJobStatusTag :status="job.status" />
              </strong>
            </div>

            <div class="summary-tile">
              <span class="summary-label">작업 유형</span>
              <strong>{{ operationalLabel(job.jobType) }}</strong>
            </div>

            <div class="summary-tile">
              <span class="summary-label">대상 데이터베이스</span>
              <strong>#{{ job.targetDatabaseId }}</strong>
            </div>

            <div class="summary-tile">
              <span class="summary-label">요청자</span>
              <strong>{{ job.requestedBy }}</strong>
            </div>
          </div>

          <el-tabs class="detail-tabs">
            <el-tab-pane label="기본 정보">
              <el-descriptions :column="2" border>
                <el-descriptions-item label="작업 번호">
                  {{ job.jobId }}
                </el-descriptions-item>
                <el-descriptions-item label="재시도">
                  {{ job.retryCount }} / {{ job.maxRetryCount }}
                </el-descriptions-item>
                <el-descriptions-item label="등록 시각">
                  {{ formatDateTime(job.createdAt) }}
                </el-descriptions-item>
                <el-descriptions-item label="실행 가능 시각">
                  {{ formatDateTime(job.availableAt) }}
                </el-descriptions-item>
                <el-descriptions-item label="시작 시각">
                  {{ formatDateTime(job.startedAt) }}
                </el-descriptions-item>
                <el-descriptions-item label="종료 시각">
                  {{ formatDateTime(job.finishedAt) }}
                </el-descriptions-item>
                <el-descriptions-item v-if="job.jobType === 'BACKUP'" :span="2">
                  <template #label>
                    복구 시작 위치
                    <FieldHelp label="복구 시작 위치" text="백업 스냅숏 이후의 변경을 재생할 바이너리 로그 파일과 바이트 위치." />
                  </template>
                  <code v-if="backupPosition">{{ backupPosition.file }} · {{ backupPosition.position }}</code>
                  <span v-else>{{ backupPositionError ? "조회 실패" : "미기록" }}</span>
                </el-descriptions-item>
              </el-descriptions>
            </el-tab-pane>

            <el-tab-pane label="실행권">
              <div class="tab-toolbar">
                <h3>작업 중복 방지 <FieldHelp label="실행권" text="한 번에 한 실행기만 작업을 처리하도록 제한 시간 동안 부여하는 권한." /></h3>
              </div>
              <el-descriptions :column="2" border>
                <el-descriptions-item label="실행권 보유자">
                  {{ formatNullable(job.leaseOwner) }}
                </el-descriptions-item>
                <el-descriptions-item label="실행권 만료 시각">
                  {{ formatDateTime(job.leaseUntil) }}
                </el-descriptions-item>
              </el-descriptions>
            </el-tab-pane>

            <el-tab-pane label="결과">
              <el-descriptions :column="1" border>
                <el-descriptions-item label="결과 코드">
                  {{ formatNullable(job.resultCode) }}
                </el-descriptions-item>
                <el-descriptions-item label="결과 메시지">
                  <pre class="diagnostic-output">{{ formatNullable(job.resultMessage) }}</pre>
                </el-descriptions-item>
              </el-descriptions>
            </el-tab-pane>
          </el-tabs>
          <section v-if="job.jobType === 'BACKUP'" class="section-stack">
            <h3>이 백업의 복원 검증</h3>
            <p>위 시작 위치는 덤프 이후 로그를 재생할 위치입니다. 아래 결과는 이 작업의 덤프를 복원해 검사한 결과이며, 특정 사고 시점까지 로그를 재생한 결과와는 구분합니다.</p>
            <el-alert v-if="verificationError" type="info" :closable="false"
              title="이 작업의 복원 검증 결과를 조회하지 못했습니다." :description="verificationError" />
            <template v-if="verification">
              <el-descriptions :column="2" border>
                <el-descriptions-item label="검증 번호">{{ verification.id }}</el-descriptions-item>
                <el-descriptions-item label="백업 / 복원 검증 Task">{{ verification.backupTaskId }} / {{ verification.restoreVerifyTaskId }}</el-descriptions-item>
                <el-descriptions-item label="기본 복원 검증">{{ operationalLabel(verification.technicalStatus ?? verification.status) }}</el-descriptions-item>
                <el-descriptions-item label="업무 정합성">{{ operationalLabel(verification.businessVerification?.status ?? 'NOT_APPLIED') }}</el-descriptions-item>
                <el-descriptions-item label="검사한 행 수">{{ verification.totalRowCount }}</el-descriptions-item>
                <el-descriptions-item label="검증 기준">{{ verification.businessVerification?.profileKey ?? '미지정' }}</el-descriptions-item>
                <el-descriptions-item label="백업 파일" :span="2">{{ verification.backupFile }}</el-descriptions-item>
              </el-descriptions>
              <el-table v-if="verification.businessVerification" :data="verification.businessVerification.ruleResults" border>
                <el-table-column prop="ruleName" label="업무 규칙" min-width="240" />
                <el-table-column label="판정" width="140">
                  <template #default="{ row }">{{ operationalLabel(row.status) }}</template>
                </el-table-column>
                <el-table-column prop="violationCount" label="위반 건수" width="140" />
                <el-table-column prop="durationMillis" label="검사 시간 (ms)" width="160" />
              </el-table>
            </template>
          </section>
        </template>

        <el-empty
          v-else-if="!loading && !errorMessage"
          description="조회된 작업 없음"
        />
      </div>
    </el-card>
  </section>
</template>
