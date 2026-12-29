<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { Refresh } from "@element-plus/icons-vue";
import { operationalLabel } from "../labels";

import {
  createBackupJob,
  createConfigurationApplyJob,
  createConfigurationCheckJob,
  createIdempotencyKey,
  getApiErrorMessage,
  getConfigurationProfiles,
  getDatabaseInstances,
} from "../api";
import OperationJobControls from "../components/OperationJobControls.vue";
import OperationJobPageAlerts from "../components/OperationJobPageAlerts.vue";

import type {
  BackupJobRequest,
  ConfigurationProfileResponse,
  CreateConfigurationApplyJobRequest,
  CreateConfigurationCheckJobRequest,
  DatabaseInstanceSummary,
  OperationJobResponse,
  OperationJobType,
} from "../types";

const router = useRouter();
const route = useRoute();
const verificationOnly = computed(() => route.meta.configurationCheck === true);

const databases = ref<DatabaseInstanceSummary[]>([]);
const profiles = ref<ConfigurationProfileResponse[]>([]);
const loadingDatabases = ref(false);
const loadingProfiles = ref(false);
const creatingJob = ref(false);
const databasesError = ref<string | null>(null);
const profilesError = ref<string | null>(null);

const activeDatabases = computed(() => {
  return databases.value.filter((database) => database.status === "ACTIVE");
});

function validateBackupRequest(
  databaseId: number | null,
  request: BackupJobRequest,
) {
  if (!databaseId) {
    return "백업 대상 DB를 선택하세요.";
  }

  if (!request.reason.trim()) {
    return "백업 사유를 입력하세요.";
  }

  if (!request.requestedBy.trim()) {
    return "요청자를 입력하세요.";
  }

  return null;
}

function validateConfigurationRequest(
  databaseId: number | null,
  profileId: number | null,
  requestedBy: string,
) {
  if (!databaseId) {
    return "작업 대상 DB를 선택하세요.";
  }

  if (!profileId) {
    return "설정 기준을 선택하세요.";
  }

  if (!requestedBy.trim()) {
    return "요청자를 입력하세요.";
  }

  return null;
}

async function loadDatabases() {
  loadingDatabases.value = true;
  databasesError.value = null;

  try {
    databases.value = await getDatabaseInstances();
  } catch (error) {
    databasesError.value = getApiErrorMessage(error);
    ElMessage.error("DB 목록을 불러오지 못했습니다.");
  } finally {
    loadingDatabases.value = false;
  }
}

async function loadProfiles() {
  loadingProfiles.value = true;
  profilesError.value = null;

  try {
    profiles.value = await getConfigurationProfiles();
  } catch (error) {
    profilesError.value = getApiErrorMessage(error);
    ElMessage.error("설정 기준 목록을 불러오지 못했습니다.");
  } finally {
    loadingProfiles.value = false;
  }
}

async function submitOperationJob(
  jobType: OperationJobType,
  databaseId: number | null,
  request:
    | BackupJobRequest
    | CreateConfigurationCheckJobRequest
    | CreateConfigurationApplyJobRequest,
) {
  if (jobType === "RESTART") {
    ElMessage.warning("재시작 요청 미지원");
    return;
  }

  const validationMessage =
    jobType === "BACKUP"
      ? validateBackupRequest(databaseId, request as BackupJobRequest)
      : validateConfigurationRequest(
          databaseId,
          (request as CreateConfigurationCheckJobRequest).profileId,
          request.requestedBy,
        );

  if (validationMessage) {
    ElMessage.warning(validationMessage);
    return;
  }

  if (
    jobType === "CONFIGURATION_APPLY" &&
    (request as CreateConfigurationApplyJobRequest).parameters.length === 0
  ) {
    ElMessage.warning("항목=값 형식의 설정을 한 줄 이상 입력하세요.");
    return;
  }

  creatingJob.value = true;

  try {
    let createdJob: OperationJobResponse;

    if (jobType === "BACKUP") {
      createdJob = await createBackupJob(
        Number(databaseId),
        {
          reason: (request.reason ?? "").trim(),
          requestedBy: request.requestedBy.trim(),
        },
        createIdempotencyKey("backup"),
      );
    } else if (jobType === "CONFIGURATION_CHECK") {
      const configurationRequest =
        request as CreateConfigurationCheckJobRequest;

      createdJob = await createConfigurationCheckJob(
        Number(databaseId),
        {
          profileId: Number(configurationRequest.profileId),
          reason: configurationRequest.reason?.trim() || undefined,
          requestedBy: configurationRequest.requestedBy.trim(),
        },
        createIdempotencyKey("config-check"),
      );
    } else {
      const configurationRequest =
        request as CreateConfigurationApplyJobRequest;

      createdJob = await createConfigurationApplyJob(
        Number(databaseId),
        {
          profileId: Number(configurationRequest.profileId),
          reason: configurationRequest.reason?.trim() || undefined,
          requestedBy: configurationRequest.requestedBy.trim(),
          parameters: configurationRequest.parameters,
        },
        createIdempotencyKey("config-apply"),
      );
    }

    void router.push(`/jobs/${createdJob.jobId}`);
    ElMessage.success(
      `${operationalLabel(createdJob.jobType)} 요청 완료 · 작업 #${createdJob.jobId}`,
    );
  } catch (error) {
    ElMessage.error(
      `운영 작업 생성에 실패했습니다. ${getApiErrorMessage(error)}`,
    );
  } finally {
    creatingJob.value = false;
  }
}

onMounted(() => {
  loadDatabases();
  loadProfiles();
});
</script>

<template>
  <section class="page-stack">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <div>
            <span>{{ verificationOnly ? "설정 점검 요청" : "작업 요청" }}</span>
          </div>

          <div class="card-actions">
            <el-button
              :icon="Refresh"
              :loading="loadingDatabases"
              @click="loadDatabases"
            >
              데이터베이스 새로고침
            </el-button>
          </div>
        </div>
      </template>

      <OperationJobPageAlerts
        :databases-error="databasesError"
        :profiles-error="profilesError"
      />

      <OperationJobControls
        :active-databases="activeDatabases"
        :profiles="profiles"
        :loading-databases="loadingDatabases"
        :loading-profiles="loadingProfiles"
        :creating-job="creatingJob"
        :verification-only="verificationOnly"
        @create-operation-job="submitOperationJob"
        @refresh-profiles="loadProfiles"
        @start-recovery="router.push(`/jobs/recovery/${$event}`)"
      />
    </el-card>
  </section>
</template>
