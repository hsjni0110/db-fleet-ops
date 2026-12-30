<script setup lang="ts">
import { computed } from "vue";
import HelpLabel from "../../components/HelpLabel.vue";
import { scalingTerms } from "./scalingTerms";
import type { Cluster, Replica, ReadScaling } from "../../api/clusterApi";
const props = defineProps<{
  cluster: Cluster;
  scaling: ReadScaling;
  replicas: Replica[];
  stale: boolean;
  metricStale: boolean;
  busy: boolean;
}>();
const emit = defineEmits<{
  configure: [];
  add: [];
  switchover: [replica: Replica];
  retire: [replica: Replica];
}>();
const members = computed(() =>
  props.replicas.filter(
    (row) =>
      row.state !== "PRIMARY" &&
      row.instanceId !== props.cluster.primaryInstanceId,
  ),
);
const changing = computed(() =>
  props.replicas.some((row) => ["CREATING", "DRAINING"].includes(row.state)),
);
const bars = computed(() => [
  { term: scalingTerms.ready, value: props.scaling.ready, kind: "ready" },
  {
    term: scalingTerms.allocated,
    value: props.scaling.allocated,
    kind: "allocated",
  },
  { term: scalingTerms.target, value: props.scaling.target, kind: "target" },
]);
const chartMaximum = computed(() =>
  Math.max(
    1,
    props.cluster.maximumReplicas,
    ...bars.value.map((bar) => bar.value),
  ),
);
const stateLabels: Record<string, string> = {
  READY: "준비 완료",
  CREATING: "생성 중",
  DRAINING: "연결 종료 대기",
  STOPPED: "중지",
  BLOCKED: "차단",
  FAILED: "실패",
};
function configured(value: number, unit: string) {
  return Number.isFinite(value) && value >= 0
    ? `${value.toLocaleString("ko-KR", { maximumFractionDigits: 2 })} ${unit}`
    : "—";
}
</script>
<template>
  <section class="scaling-panel" aria-labelledby="scaling-title">
    <header>
      <div class="title">
        <h2 id="scaling-title">Auto Scaling</h2>
        <span class="badge">{{ scaling.enabled ? "활성" : "비활성" }}</span>
      </div>
      <el-button :disabled="busy || stale" @click="emit('configure')"
        >설정</el-button
      >
    </header>
    <p v-if="stale" class="notice" role="status">
      상태 갱신 지연 · 마지막 수집값
    </p>
    <div class="overview">
      <section class="replica-chart" aria-label="Replica 수 현황">
        <div class="section-title">
          <h3>Replica 현황</h3>
          <span
            >최소 {{ cluster.minimumReplicas }} · 최대
            {{ cluster.maximumReplicas }}</span
          >
        </div>
        <div v-for="bar in bars" :key="bar.kind" class="bar-row">
          <HelpLabel v-bind="bar.term" />
          <div class="track" aria-hidden="true">
            <div
              :class="['bar', bar.kind]"
              :style="{ width: `${(bar.value / chartMaximum) * 100}%` }"
            />
          </div>
          <strong>{{ bar.value }}개</strong>
        </div>
      </section>
      <section aria-label="Auto Scaling 현재 설정">
        <h3>현재 설정</h3>
        <table class="settings">
          <tbody>
            <tr>
              <th scope="row"><HelpLabel v-bind="scalingTerms.outCpu" /></th>
              <td>{{ configured(scaling.scaleOutCpuPercent, "%") }}</td>
            </tr>
            <tr>
              <th scope="row"><HelpLabel v-bind="scalingTerms.inCpu" /></th>
              <td>{{ configured(scaling.scaleInCpuPercent, "%") }}</td>
            </tr>
            <tr>
              <th scope="row"><HelpLabel v-bind="scalingTerms.diskRead" /></th>
              <td>
                {{
                  scaling.scaleOutDiskReadMiB > 0
                    ? configured(scaling.scaleOutDiskReadMiB, "MiB/s")
                    : "사용 안 함"
                }}
              </td>
            </tr>
            <tr>
              <th scope="row"><HelpLabel v-bind="scalingTerms.window" /></th>
              <td>{{ scaling.outSeconds }}초 / {{ scaling.inSeconds }}초</td>
            </tr>
            <tr>
              <th scope="row"><HelpLabel v-bind="scalingTerms.cooldown" /></th>
              <td>{{ scaling.cooldownSeconds }}초</td>
            </tr>
            <tr>
              <th scope="row"><HelpLabel v-bind="scalingTerms.metrics" /></th>
              <td>
                {{
                  metricStale
                    ? scaling.sample
                      ? "만료"
                      : "수신 없음"
                    : "수신 중"
                }}
              </td>
            </tr>
          </tbody>
        </table>
      </section>
    </div>
    <p v-if="scaling.enabled && scaling.reason" class="notice" role="status">
      {{ scaling.reason }}
    </p>
    <p v-if="scaling.expansionEffectReason" class="notice">
      증설 효과 평가 · {{ scaling.expansionEffectReason }}
    </p>
    <p v-if="scaling.lastScaleOutBlockedReason" class="notice" role="status">
      최근 증설 차단 · {{ scaling.lastScaleOutBlockedAt ? new Date(scaling.lastScaleOutBlockedAt).toLocaleString('ko-KR') : '' }}
      — {{ scaling.lastScaleOutBlockedReason }}
    </p>
    <table
      v-if="scaling.sample && !metricStale"
      class="settings"
      aria-label="자동 확장 판단 지표"
    >
      <tbody>
        <tr>
          <th>Replica 최대 CPU</th>
          <td>{{ configured(scaling.sample.maxCpuPercent, "%") }}</td>
        </tr>
        <tr>
          <th>호스트 CPU</th>
          <td>{{ configured(scaling.sample.hostCpuPercent, "%") }}</td>
        </tr>
        <tr>
          <th>호스트 가용 메모리</th>
          <td>
            {{
              (scaling.sample.hostMemoryAvailableBytes / 1073741824).toFixed(1)
            }}
            GiB
          </td>
        </tr>
      </tbody>
    </table>
    <router-link
      v-if="scaling.pendingJobId"
      :to="`/jobs/${scaling.pendingJobId}`"
      >진행 작업</router-link
    >
    <slot name="settings" />
    <div class="section-title member-title">
      <h3>Replica 목록</h3>
      <el-button
        :disabled="
          busy ||
          stale ||
          changing ||
          scaling.allocated >= cluster.maximumReplicas
        "
        @click="emit('add')"
        >Replica 추가</el-button
      >
    </div>
    <div class="table-scroll">
      <table class="members">
        <thead>
          <tr>
            <th scope="col">노드</th>
            <th scope="col">상태</th>
            <th scope="col">읽기 라우팅</th>
            <th scope="col">복제 지연</th>
            <th scope="col">작업</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, index) in members" :key="row.instanceId">
            <th scope="row">Replica {{ index + 1 }}</th>
            <td>
              {{ stateLabels[row.state] ?? row.state }}
              <p v-if="row.reason" class="raw-error">{{ row.reason }}</p>
            </td>
            <td>
              {{
                stale || !row.observationFresh
                  ? "확인 불가"
                  : row.eligible
                    ? "포함"
                    : "제외"
              }}
            </td>
            <td>
              {{
                stale ||
                !row.observationFresh ||
                row.observation.lagSeconds == null
                  ? "—"
                  : `${row.observation.lagSeconds}초`
              }}
            </td>
            <td>
              <div class="row-actions">
                <router-link :to="`/jobs/${row.retireJobId ?? row.jobId}`"
                  >작업 로그</router-link
                >
                <el-button
                  size="small"
                  :disabled="
                    busy || stale || !row.eligible || row.state !== 'READY'
                  "
                  @click="emit('switchover', row)"
                  >Switchover</el-button
                >
                <el-button
                  size="small"
                  :disabled="
                    busy ||
                    stale ||
                    row.state !== 'READY' ||
                    scaling.ready <= cluster.minimumReplicas
                  "
                  @click="emit('retire', row)"
                  >제거</el-button
                >
              </div>
            </td>
          </tr>
          <tr v-if="!members.length">
            <td colspan="5" class="empty">등록된 Replica가 없습니다.</td>
          </tr>
        </tbody>
      </table>
    </div>
  </section>
</template>
<style scoped>
.scaling-panel {
  border: 1px solid #dedede;
  border-radius: 12px;
  background: #fff;
  padding: 24px;
  color: #303030;
}
header,
.title,
.section-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.title {
  justify-content: flex-start;
}
h2 {
  font-size: 18px;
  margin: 0;
}
h3 {
  font-size: 14px;
  margin: 0 0 12px;
}
.badge {
  background: #f2f2f2;
  border-radius: 4px;
  padding: 4px 8px;
  font-size: 12px;
}
.overview {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 32px;
  margin-top: 24px;
}
.section-title span {
  color: #666;
  font-size: 12px;
}
.bar-row {
  display: grid;
  grid-template-columns: 145px 1fr 48px;
  gap: 12px;
  align-items: center;
  margin: 20px 0;
  font-size: 13px;
}
.bar-row strong {
  text-align: right;
  font-variant-numeric: tabular-nums;
}
.track {
  height: 16px;
  background: #f1f1f1;
  border-radius: 3px;
  overflow: hidden;
}
.bar {
  height: 100%;
  border-radius: 3px;
  background: #777;
}
.ready {
  background: #456a55;
}
.target {
  background: #fff;
  border: 1px solid #555;
  box-sizing: border-box;
}
table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}
th {
  text-align: left;
  font-weight: 500;
}
th,
td {
  padding: 12px;
  border-bottom: 1px solid #ededed;
  vertical-align: top;
}
.settings th {
  color: #666;
  padding-left: 0;
}
.settings td {
  text-align: right;
}
.member-title {
  margin-top: 24px;
}
.table-scroll {
  overflow-x: auto;
}
.members {
  min-width: 640px;
  margin-top: 12px;
}
.members thead {
  background: #fafafa;
}
.row-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.row-actions .el-button {
  margin: 0;
}
.raw-error {
  max-width: 340px;
  overflow-wrap: anywhere;
  font-family: monospace;
  font-size: 12px;
  color: #9b3232;
  margin-bottom: 0;
}
.notice {
  color: #94511e;
}
.empty {
  text-align: center;
  color: #666;
  padding: 24px;
}
@media (max-width: 900px) {
  .overview {
    grid-template-columns: 1fr;
    gap: 20px;
  }
  .scaling-panel {
    padding: 16px;
  }
}
</style>
