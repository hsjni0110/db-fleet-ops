<script setup lang="ts">
import { computed, reactive, ref, watch } from "vue";
import { Plus, Refresh } from "@element-plus/icons-vue";

import { operationalLabel } from "../labels";
import FieldHelp from "./FieldHelp.vue";

import type {
  BackupJobRequest,
  ConfigurationApplyParameterRequest,
  ConfigurationProfileResponse,
  CreateConfigurationApplyJobRequest,
  CreateConfigurationCheckJobRequest,
  DatabaseInstanceSummary,
  OperationJobType,
} from "../types";

interface OperationJobFormState {
  databaseId: number | null;
  profileId: number | null;
  reason: string;
  requestedBy: string;
  parametersText: string;
}

const props = defineProps<{
  activeDatabases: DatabaseInstanceSummary[];
  profiles: ConfigurationProfileResponse[];
  loadingDatabases: boolean;
  loadingProfiles: boolean;
  creatingJob: boolean;
  verificationOnly?: boolean;
}>();

const emit = defineEmits<{
  createOperationJob: [
    jobType: OperationJobType,
    databaseId: number | null,
    request:
      | BackupJobRequest
      | CreateConfigurationCheckJobRequest
      | CreateConfigurationApplyJobRequest,
  ];
  refreshProfiles: [];
  startRecovery: [databaseId: number];
}>();

const descriptions = {
  BACKUP:
    "선택한 DB 접속점에서 논리 백업을 생성하고 임시 DB에 복원해 검사합니다. Replica를 자동 선택하지 않습니다.",
  RECOVERY:
    "백업과 Binlog로 별도 복구본을 만듭니다. 복구 계획과 검증을 거치며 서비스 전환은 별도로 요청합니다.",
  CONFIGURATION_CHECK:
    "실제 MySQL 설정을 설정 기준과 비교합니다. DB 설정값은 변경하지 않습니다.",
  CONFIGURATION_APPLY:
    "설정 기준에서 적용을 허용한 동적 파라미터를 실제 DB에 변경합니다.",
};
const jobTypeOptions = computed(() =>
  (props.verificationOnly
    ? ["CONFIGURATION_CHECK"]
    : ["BACKUP", "RECOVERY", "CONFIGURATION_APPLY"]
  ).map((value) => ({
    value: value as keyof typeof descriptions,
    label: value === "RECOVERY" ? "복구" : operationalLabel(value),
  })),
);
const selectedJobType = ref<keyof typeof descriptions>(
  props.verificationOnly ? "CONFIGURATION_CHECK" : "BACKUP",
);
watch(
  () => props.verificationOnly,
  (value) => {
    selectedJobType.value = value ? "CONFIGURATION_CHECK" : "BACKUP";
  },
);

const jobForm = reactive<OperationJobFormState>({
  databaseId: null,
  profileId: null,
  reason: "콘솔 수동 작업",
  requestedBy: "local-user",
  parametersText: "",
});

const eligibleDatabases = computed(() =>
  selectedJobType.value === "RECOVERY"
    ? props.activeDatabases.filter((database) => database.engine === "MYSQL")
    : props.activeDatabases,
);
watch(
  eligibleDatabases,
  (databases) => {
    if (!databases.some((database) => database.id === jobForm.databaseId))
      jobForm.databaseId = databases[0]?.id ?? null;
  },
  { immediate: true },
);

const activeProfiles = computed(() => {
  return props.profiles.filter((profile) => profile.status === "ACTIVE");
});

const selectedProfile = computed(() => {
  return activeProfiles.value.find(
    (profile) => profile.profileId === jobForm.profileId,
  );
});

const isConfigurationJob = computed(() => {
  return (
    selectedJobType.value === "CONFIGURATION_CHECK" ||
    selectedJobType.value === "CONFIGURATION_APPLY"
  );
});

function parseApplyParameters() {
  const parameters: ConfigurationApplyParameterRequest[] = [];

  for (const rawLine of jobForm.parametersText.split("\n")) {
    const line = rawLine.trim();

    if (!line) {
      continue;
    }

    const separatorIndex = line.indexOf("=");

    if (separatorIndex <= 0 || separatorIndex === line.length - 1) {
      return null;
    }

    parameters.push({
      parameterName: line.slice(0, separatorIndex).trim(),
      targetValue: line.slice(separatorIndex + 1).trim(),
    });
  }

  return parameters;
}

function buildApplyParametersText(
  profile: ConfigurationProfileResponse | undefined,
) {
  if (!profile) {
    return "";
  }

  return profile.parameters
    .filter((parameter) => parameter.dynamic && parameter.applyAllowed)
    .map((parameter) => `${parameter.parameterName}=${parameter.expectedValue}`)
    .join("\n");
}

function submitOperationJob() {
  if (selectedJobType.value === "RECOVERY") {
    if (
      jobForm.databaseId &&
      eligibleDatabases.value.some(
        (database) => database.id === jobForm.databaseId,
      )
    )
      emit("startRecovery", jobForm.databaseId);
    return;
  }
  if (selectedJobType.value === "BACKUP") {
    emit("createOperationJob", selectedJobType.value, jobForm.databaseId, {
      reason: jobForm.reason,
      requestedBy: jobForm.requestedBy,
    });
    return;
  }

  if (selectedJobType.value === "CONFIGURATION_CHECK") {
    emit("createOperationJob", selectedJobType.value, jobForm.databaseId, {
      profileId: Number(jobForm.profileId),
      reason: jobForm.reason,
      requestedBy: jobForm.requestedBy,
    });
    return;
  }

  if (selectedJobType.value === "CONFIGURATION_APPLY") {
    const parameters = parseApplyParameters();

    if (!parameters || parameters.length === 0) {
      emit("createOperationJob", selectedJobType.value, jobForm.databaseId, {
        profileId: Number(jobForm.profileId),
        reason: jobForm.reason,
        requestedBy: jobForm.requestedBy,
        parameters: [],
      });
      return;
    }

    emit("createOperationJob", selectedJobType.value, jobForm.databaseId, {
      profileId: Number(jobForm.profileId),
      reason: jobForm.reason,
      requestedBy: jobForm.requestedBy,
      parameters,
    });
  }
}

watch(activeProfiles, (profiles) => {
  if (!jobForm.profileId && profiles.length > 0) {
    jobForm.profileId = profiles[0].profileId;
  }
});

watch(
  selectedProfile,
  (profile) => {
    jobForm.parametersText = buildApplyParametersText(profile);
  },
  { immediate: true },
);
</script>

<template>
  <div class="operation-job-controls">
    <el-form label-position="top" class="operation-job-form" @submit.prevent>
      <el-form-item label="작업 유형">
        <div class="job-type-options" role="radiogroup" aria-label="작업 유형">
          <div
            v-for="option in jobTypeOptions"
            :key="option.value"
            :class="[
              'job-type-option',
              { selected: selectedJobType === option.value },
            ]"
          >
            <label
              ><input
                type="radio"
                v-model="selectedJobType"
                :value="option.value"
                name="job-type"
              />{{ option.label }}</label
            >
            <FieldHelp
              :label="option.label"
              :text="descriptions[option.value]"
            />
          </div>
        </div>
      </el-form-item>

      <div class="operation-job-form-grid">
        <el-form-item label="대상 데이터베이스" required>
          <el-select
            v-model="jobForm.databaseId"
            class="full-width"
            placeholder="데이터베이스 검색"
            filterable
            :loading="loadingDatabases"
            :disabled="eligibleDatabases.length === 0"
          >
            <el-option
              v-for="database in eligibleDatabases"
              :key="database.id"
              :label="`${database.name} (#${database.id})`"
              :value="database.id"
            />
          </el-select>
        </el-form-item>

        <el-form-item v-if="isConfigurationJob" label="설정 기준" required>
          <el-select
            v-model="jobForm.profileId"
            class="full-width"
            placeholder="설정 기준 선택"
            :loading="loadingProfiles"
            :disabled="activeProfiles.length === 0"
          >
            <el-option
              v-for="profile in activeProfiles"
              :key="profile.profileId"
              :label="`${profile.profileName} (#${profile.profileId})`"
              :value="profile.profileId"
            />
          </el-select>
        </el-form-item>

        <el-form-item
          v-if="selectedJobType !== 'RECOVERY'"
          label="요청자"
          required
        >
          <el-input v-model="jobForm.requestedBy" placeholder="local-user" />
        </el-form-item>

        <el-form-item
          v-if="selectedJobType !== 'RECOVERY'"
          label="작업 사유"
          required
        >
          <el-input v-model="jobForm.reason" placeholder="예: 정기 백업" />
        </el-form-item>
      </div>

      <div
        v-if="selectedJobType === 'CONFIGURATION_APPLY'"
        class="setting-values"
      >
        <label for="job-setting-values">적용할 설정값</label>
        <FieldHelp
          label="적용할 설정값"
          text="한 줄에 항목=값 한 쌍 입력. 재시작 없이 변경 가능한 허용 항목만 적용."
        />
        <el-input
          id="job-setting-values"
          v-model="jobForm.parametersText"
          type="textarea"
          :rows="4"
          aria-required="true"
          placeholder="slow_query_log=ON"
        />
      </div>

      <div v-if="isConfigurationJob" class="operation-job-secondary-actions">
        <el-button
          :icon="Refresh"
          :loading="loadingProfiles"
          @click="emit('refreshProfiles')"
        >
          설정 기준 새로고침
        </el-button>
      </div>

      <div class="form-submit">
        <el-button
          type="primary"
          :icon="Plus"
          :loading="creatingJob"
          :disabled="
            eligibleDatabases.length === 0 ||
            (isConfigurationJob && !activeProfiles.length)
          "
          @click="submitOperationJob"
        >
          {{
            selectedJobType === "RECOVERY"
              ? "복구 계획"
              : `${operationalLabel(selectedJobType)} 요청`
          }}
        </el-button>
      </div>
    </el-form>
  </div>
</template>

<style scoped>
.job-type-options {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  width: 100%;
}
.job-type-option {
  display: flex;
  gap: 24px;
  justify-content: space-between;
  align-items: center;
  border: 1px solid #ddd;
  border-radius: 8px;
  padding: 16px;
  min-width: 160px;
}
.job-type-option.selected {
  border-color: #333;
  background: #f7f7f7;
}
.job-type-option label {
  display: flex;
  gap: 8px;
  align-items: center;
  cursor: pointer;
}
input[type="radio"] {
  accent-color: #333;
}
</style>
