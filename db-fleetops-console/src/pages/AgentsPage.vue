<script setup lang="ts">
import AgentHeartbeatHelp from "../components/AgentHeartbeatHelp.vue";
import { operationalLabel } from "../labels";
import { computed, onMounted, ref } from "vue";
import { useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { Refresh, View } from "@element-plus/icons-vue";

import { getAgents, getApiErrorMessage } from "../api";
import type { AgentConsoleResponse, AgentStatus } from "../types";

const router = useRouter();

const agents = ref<AgentConsoleResponse[]>([]);
const loading = ref(false);
const errorMessage = ref<string | null>(null);

const hasAgents = computed(() => agents.value.length > 0);

function getStatusTagType(status: AgentStatus) {
  if (status === "ONLINE") {
    return "success";
  }

  if (status === "OFFLINE") {
    return "warning";
  }

  if (status === "DISABLED") {
    return "danger";
  }

  return "info";
}

function formatNullable(value?: string | number | null) {
  if (value === null || value === undefined || value === "") {
    return "-";
  }

  return String(value);
}

async function loadAgents() {
  loading.value = true;
  errorMessage.value = null;

  try {
    agents.value = await getAgents();
  } catch (error) {
    errorMessage.value = getApiErrorMessage(error);
    ElMessage.error("실행기 목록을 불러오지 못했습니다.");
  } finally {
    loading.value = false;
  }
}

function openAgentDetail(agentId: number) {
  router.push({
    name: "AgentDetail",
    params: {
      agentId,
    },
  });
}

onMounted(loadAgents);
</script>

<template>
  <section class="page-stack">
    <el-card shadow="never">
      <template #header>
        <div class="card-header">
          <div>
            <span>실행기 목록</span>
          </div>

          <div class="card-actions">
            <el-button :icon="Refresh" :loading="loading" @click="loadAgents">
              새로고침
            </el-button>
          </div>
        </div>
      </template>

      <el-alert
        v-if="errorMessage"
        class="page-alert"
        type="error"
        :title="errorMessage"
        show-icon
        :closable="false"
      />

      <AgentHeartbeatHelp />

      <el-table border scrollbar-tabindex="0"
        v-if="hasAgents || loading"
        v-loading="loading"
        class="console-table"
        :data="agents"
      >
        <el-table-column prop="agentId" label="실행기 번호" width="100" />

        <el-table-column label="실행기 이름" min-width="190">
          <template #default="{ row }">
            <div class="table-primary-cell">
              <strong>{{ row.agentName }}</strong>
              <small>{{ row.hostname }}</small>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="호스트 주소" min-width="210">
          <template #default="{ row }">
            <div class="table-primary-cell">
              <strong>{{ row.hostname }}</strong>
              <small>{{ row.ipAddress }}</small>
            </div>
          </template>
        </el-table-column>

        <el-table-column label="운영체제·아키텍처" min-width="190">
          <template #default="{ row }">
            <div class="table-primary-cell">
              <strong>{{ row.osName }}</strong>
              <small>{{ row.architecture }}</small>
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="agentVersion" label="버전" width="120" />

        <el-table-column label="상태" width="175">
          <template #default="{ row }">
            <el-tag :type="getStatusTagType(row.status)">
              {{ row.status }} · {{ operationalLabel(row.status) }}
            </el-tag>
          </template>
        </el-table-column>

        <el-table-column label="마지막 heartbeat" min-width="190">
          <template #default="{ row }">
            {{ formatNullable(row.lastHeartbeatAt) }}
          </template>
        </el-table-column>

        <el-table-column label="heartbeat 경과 시간" width="170">
          <template #default="{ row }">
            {{ row.heartbeatDelaySeconds == null ? '기록 없음' : `${row.heartbeatDelaySeconds}초` }}
          </template>
        </el-table-column>

        <el-table-column label="관리" width="130">
          <template #default="{ row }">
            <div class="table-actions">
              <el-button
                type="primary"
                plain
                size="small"
                :icon="View"
                @click="openAgentDetail(row.agentId)"
              >
                상세
              </el-button>
            </div>
          </template>
        </el-table-column>
      </el-table>

      <el-empty
        v-else
        description="등록된 실행기 없음"
      />
    </el-card>
  </section>
</template>
