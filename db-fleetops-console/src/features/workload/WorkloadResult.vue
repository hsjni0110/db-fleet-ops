<script setup lang="ts">
import { computed } from "vue";
import type { Workload } from "./types";
import { activeRuntime, stateLabel } from "./workloadForm";
import {
  formatMetric,
  formatRunTime,
  runOutcome,
} from "./workloadPresentation";
const props = defineProps<{ workload: Workload }>();
defineEmits<{ stop: [workload: Workload] }>();
const statusTone = computed(() => {
  const w = props.workload;
  if (w.state === "FAILED") return "danger";
  if (
    (w.result?.failed ?? 0) > 0 ||
    (w.result?.unknown ?? 0) > 0 ||
    w.state === "REQUIRES_INSPECTION"
  )
    return "warning";
  return w.state === "SUCCEEDED" ? "" : "neutral";
});
const insertGroups = [
  {
    title: "트랜잭션",
    metrics: [
      ["attempted", "시도"],
      ["committed", "커밋 확정"],
      ["failed", "실패"],
      ["unknown", "결과 미확정"],
      ["notStarted", "미시작"],
      ["insertedRows", "삽입 행"],
    ],
  },
  {
    title: "처리량 · 응답 시간",
    metrics: [
      ["actualTps", "실제 TPS"],
      ["elapsedSeconds", "경과 (초)"],
      ["p50Millis", "p50 (ms)"],
      ["p95Millis", "p95 (ms)"],
      ["p99Millis", "p99 (ms)"],
    ],
  },
] as const;
const isSelect = computed(() => props.workload.spec.operation === "SELECT");
const groups = computed(() =>
  isSelect.value
    ? ([
        {
          title: "조회",
          metrics: [
            ["attempted", "시도"],
            ["completedQueries", "조회 완료"],
            ["failed", "실패"],
            ["notStarted", "미시작"],
            ["readRows", "반환 행"],
            ["readBytes", "수신 값 (bytes)"],
          ],
        },
        {
          title: "처리량 · 응답 시간",
          metrics: [
            ["actualQps", "실제 QPS"],
            ["elapsedSeconds", "경과 (초)"],
            ["p50Millis", "p50 (ms)"],
            ["p95Millis", "p95 (ms)"],
            ["p99Millis", "p99 (ms)"],
          ],
        },
      ] as const)
    : insertGroups,
);
const failureEntries = computed(() =>
  Object.entries(props.workload.result?.errors ?? {}).sort(
    (a, b) => b[1] - a[1],
  ),
);
const samples = (code: string) =>
  props.workload.result?.errorSamples?.filter((s) => s.code === code) ?? [];
</script>
<template>
  <article class="run-result">
    <header class="run-header">
      <div class="run-heading">
        <span :class="['status', statusTone]">{{
          runOutcome(workload) || stateLabel(workload)
        }}</span
        ><strong class="target"
          >{{ workload.spec.operation || "INSERT" }} ·
          {{ workload.spec.databaseName
          }}{{
            workload.spec.tableName ? "." + workload.spec.tableName : ""
          }}</strong
        >
      </div>
      <time :datetime="workload.createdAt"
        >{{ formatRunTime(workload.createdAt) }} KST</time
      >
    </header>
    <p v-if="workload.reason" class="notice">{{ workload.reason }}</p>
    <div v-for="group in groups" :key="group.title" class="metric-group">
      <h3>{{ group.title }}</h3>
      <dl>
        <div
          v-for="[key, label] in group.metrics"
          :key="key"
          :class="{
            'failed-metric':
              key === 'failed' && (workload.result?.failed ?? 0) > 0,
          }"
        >
          <dt>{{ label }}</dt>
          <dd :title="String(workload.result?.[key] ?? '미기록')">
            {{
              formatMetric(
                workload.result?.[key],
                [
                  "actualTps",
                  "actualQps",
                  "elapsedSeconds",
                  "p50Millis",
                  "p95Millis",
                  "p99Millis",
                ].includes(key),
              )
            }}
          </dd>
        </div>
      </dl>
    </div>
    <p v-if="workload.result?.unknown" class="notice">
      결과 미확정 트랜잭션은 커밋 여부를 확인해야 합니다. 자동 재실행하지
      않습니다.
    </p>
    <section
      v-if="failureEntries.length"
      class="failures"
      aria-label="실패 원인"
    >
      <h3>오류 로그</h3>
      <div v-for="[code, count] in failureEntries" :key="code" class="failure">
        <div class="failure-heading">
          <code>{{ code }}</code
          ><span>{{ formatMetric(count) }}건</span>
        </div>
        <div
          v-for="sample in samples(code)"
          :key="sample.requestNumber"
          class="error-sample"
        >
          <pre>{{ sample.message || "오류 원문 미수집" }}</pre>
          <small
            >요청 {{ formatMetric(sample.requestNumber) }} · {{ sample.phase
            }}<template v-if="sample.sqlState">
              · SQLSTATE {{ sample.sqlState }}</template
            ></small
          >
        </div>
        <p v-if="!samples(code).length" class="missing-evidence">
          오류 원문 미수집
        </p>
      </div>
    </section>
    <details v-if="isSelect" class="query-details">
      <summary>SQL · 접속 대상</summary>
      <p>
        {{ workload.spec.target
        }}<template v-if="workload.spec.replicaInstanceId">
          · {{ workload.spec.replicaInstanceId }}</template
        >
      </p>
      <pre>{{ workload.spec.query }}</pre>
      <p>서버별 요청 수 (server_uuid)</p>
      <div v-for="(count, uuid) in workload.result?.servedBy" :key="uuid">
        <code>{{ uuid }}</code> · {{ formatMetric(count) }}
      </div>
      <p>
        반환 행·수신 값은 중단된 조회에서 이미 수신한 데이터도 포함합니다. DB
        스캔 행 수·네트워크 전송량과는 다릅니다.
      </p>
    </details>
    <footer>
      <span
        >실행 프로세스:
        {{
          workload.runtimeStopped ? "종료 확인" : "종료 미확인 · 자원 예약 중"
        }}
        · 집계:
        {{
          workload.result?.complete === true
            ? "완료"
            : workload.result?.complete === false
              ? "진행 중 또는 불완전"
              : "미확인"
        }}</span
      >
      <nav aria-label="실행 관련 정보">
        <RouterLink :to="`/jobs/${workload.jobId}`"
          >작업 #{{ workload.jobId }}</RouterLink
        ><RouterLink
          :to="{ path: '/clusters', query: { clusterId: workload.clusterId } }"
          :title="workload.clusterId"
          >클러스터 보기</RouterLink
        ><button
          v-if="activeRuntime(workload)"
          :disabled="workload.stopRequested"
          @click="$emit('stop', workload)"
        >
          {{
            workload.stopRequested ? "중지 요청됨 · 종료 대기" : "새 요청 중지"
          }}
        </button>
      </nav>
    </footer>
  </article>
</template>
<style scoped>
.query-details {
  font-size: 12px;
  margin-top: 20px;
}
.query-details pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.query-details code {
  overflow-wrap: anywhere;
}
.error-sample pre {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font:
    13px/1.7 ui-monospace,
    monospace;
}
.error-sample small {
  color: #666;
}
.run-result {
  min-width: 0;
  border: 1px solid var(--border, #dedede);
  border-radius: 10px;
  padding: 24px;
  margin-top: 16px;
  background: var(--surface, #fff);
}
.run-header,
.run-heading,
.failure-heading,
footer,
nav {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  align-items: center;
}
.run-header {
  justify-content: space-between;
  padding-bottom: 20px;
  border-bottom: 1px solid var(--border, #dedede);
}
.target {
  overflow-wrap: anywhere;
  min-width: 0;
  font-size: 15px;
}
time,
footer {
  font-size: 12px;
  color: #737373;
}
.status {
  color: #404040;
  background: #f5f5f5;
  border: 1px solid #dedede;
  border-radius: 5px;
  font-size: 12px;
  font-weight: 600;
  padding: 4px 8px;
}
.status.danger {
  color: #b42318;
  background: #fafafa;
  border-color: #dedede;
}
.status.neutral {
  color: #525252;
  background: #f5f5f5;
  border-color: #d4d4d4;
}
.status.warning {
  color: #a12622;
  background: #fafafa;
  border-color: #dedede;
}
h3 {
  font-size: 12px;
  margin: 0 0 14px;
  color: #737373;
  font-weight: 600;
}
.metric-group {
  margin-top: 22px;
}
dl {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(min(145px, 100%), 1fr));
  gap: 16px;
  margin: 0;
}
dl > div {
  min-width: 0;
  padding: 12px;
  background: #fafafa;
  border-radius: 6px;
}
dt {
  font-size: 12px;
  color: #737373;
}
dd {
  margin: 8px 0 0;
  font-size: 22px;
  font-weight: 600;
  line-height: 1.35;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.failed-metric dd {
  color: #b42318;
}
.failures {
  margin-top: 24px;
  border: 1px solid #dedede;
  border-radius: 7px;
  background: #fafafa;
  padding: 16px;
}
.failures h3 {
  color: #a12622;
  display: flex;
  gap: 10px;
}
.failure + .failure {
  border-top: 1px solid #dedede;
  margin-top: 16px;
  padding-top: 16px;
}
.failure-heading {
  font-size: 13px;
}
.failure-heading span {
  margin-left: auto;
  font-weight: 600;
}
.failure-heading code {
  color: #a12622;
  font-size: 12px;
}
p {
  font-size: 13px;
  line-height: 1.6;
  margin: 8px 0;
  overflow-wrap: anywhere;
}
.missing-evidence {
  color: #737373;
  font-size: 12px;
}
.notice {
  padding: 12px;
  background: #fafafa;
}
footer {
  justify-content: space-between;
  gap: 14px;
  border-top: 1px solid var(--border, #dedede);
  padding-top: 16px;
  margin-top: 24px;
}
nav {
  font-size: 12px;
}
button {
  border: 1px solid #b42318;
  background: white;
  color: #b42318;
  border-radius: 5px;
  padding: 8px 12px;
  cursor: pointer;
}
button:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
button:focus-visible,
a:focus-visible {
  outline: 2px solid #303030;
  outline-offset: 3px;
}
@media (max-width: 600px) {
  .run-result {
    padding: 16px;
  }
  dd {
    font-size: 20px;
  }
  .failure-heading span {
    margin-left: 0;
  }
}
</style>
