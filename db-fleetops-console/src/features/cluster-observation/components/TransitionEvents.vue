<script setup lang="ts">
import { computed, ref, watch } from "vue";
import HelpLabel from "../../../components/HelpLabel.vue";
import {
  eventTitle,
  eventDescription,
  statusLabel,
  sourceLabel,
  logRoles,
  evidenceLabels,
} from "../transitionDescriptions";
import { observedStages, transitionStage } from "../transitionFlow";
import type { TransitionRun } from "../../../api/clusterApi";
import type { TransitionTimeline } from "../types";
import {
  filterLogs,
  isProblem,
  orderedLogs,
  selectedLog,
  surroundingLogs,
} from "../transitionLogs";
const props = defineProps<{
  available: boolean;
  transitions: TransitionRun[];
  selectedId: string;
  timeline: TransitionTimeline | null;
  loading: boolean;
  error: string;
}>();
const emit = defineEmits<{ select: [id: string] }>();
const query = ref("");
const stage = ref("");
const stages = computed(() => observedStages(logs.value));
const source = ref("");
const problemsOnly = ref(false);
const electionOnly = ref(false);
const selectedEventId = ref("");
const contextId = ref("");
const selectedRun = computed(() =>
  props.transitions.find((run) => run.id === props.selectedId),
);
const currentTimeline = computed(() =>
  props.timeline?.transitionId === props.selectedId && !props.error
    ? props.timeline
    : null,
);
const logs = computed(() => orderedLogs(currentTimeline.value?.events ?? []));
const visibleLogs = computed(() =>
  contextId.value
    ? surroundingLogs(logs.value, contextId.value)
    : filterLogs(logs.value, {
        query: query.value,
        source: source.value,
        problemsOnly: problemsOnly.value,
        electionOnly: electionOnly.value,
      }).filter(
        (event) => !stage.value || transitionStage(event.phase) === stage.value,
      ),
);
const active = computed(() =>
  selectedLog(visibleLogs.value, selectedEventId.value),
);
const eventFields = computed(() =>
  active.value
    ? {
        phase: active.value.phase,
        status: active.value.status,
        source: active.value.evidenceSource,
        occurredAt: active.value.occurredAt,
        recordedAt: active.value.recordedAt,
        targetInstanceId: active.value.targetInstanceId,
        eventId: active.value.id,
      }
    : {},
);
const runFields = computed(() =>
  selectedRun.value
    ? {
        transitionId: selectedRun.value.id,
        jobId: selectedRun.value.jobId,
        reason: selectedRun.value.reason,
        sourceInstanceId: selectedRun.value.sourceInstanceId,
        targetInstanceId: selectedRun.value.targetInstanceId,
        strategy: selectedRun.value.strategy,
        policyVersion: selectedRun.value.policyVersion,
        mutationStarted: selectedRun.value.mutationStarted,
        serviceRestored: selectedRun.value.serviceRestored,
        dataLossPossible: selectedRun.value.dataLossPossible,
        ...currentTimeline.value?.evidence,
      }
    : {},
);
watch(
  () => props.selectedId,
  () => {
    stage.value = "";
    selectedEventId.value = "";
    contextId.value = "";
    query.value = "";
    source.value = "";
    problemsOnly.value = false;
    electionOnly.value = false;
  },
);
function time(value: string | null, date = false) {
  if (!value || !Number.isFinite(Date.parse(value))) return "—";
  return new Date(value).toLocaleString(
    "ko-KR",
    date
      ? {}
      : {
          hour12: false,
          hour: "2-digit",
          minute: "2-digit",
          second: "2-digit",
          fractionalSecondDigits: 3,
        },
  );
}
function fieldValue(value: unknown) {
  if (typeof value === "boolean") return value ? "예" : "아니요";
  if (value === "LOSSLESS") return "무손실 우선";
  if (value === "BEST_EFFORT") return "가용성 우선";
  return value === null || value === undefined
    ? "미기록"
    : value === ""
      ? '""'
      : String(value);
}
function filterPhase() {
  if (!active.value) return;
  query.value = active.value.phase;
  source.value = "";
  problemsOnly.value = false;
  contextId.value = "";
}
</script>
<template>
  <section class="transition-logs" aria-labelledby="transition-heading">
    <header>
      <h2 id="transition-heading">전환 로그</h2>
      <select
        :value="selectedId"
        aria-label="전환 이력 선택"
        @change="emit('select', ($event.target as HTMLSelectElement).value)"
      >
        <option value="">전환 선택</option>
        <option v-for="run in transitions" :key="run.id" :value="run.id">
          {{ time(run.createdAt, true) }}
        </option>
      </select>
    </header>
    <p v-if="!available" role="status">전환 이력을 조회할 수 없습니다.</p>
    <p v-else-if="!transitions.length">전환 이력이 없습니다.</p>
    <template v-else-if="selectedRun">
      <div class="transition-route" aria-label="전환 대상">
        <span>기존 Primary </span><b aria-hidden="true">→</b
        ><span
          >승격 대상
          <span>{{
            selectedRun.targetInstanceId ? "Replica" : "미선정"
          }}</span></span
        >
      </div>
      <nav class="stage-navigation" aria-label="전환 단계">
        <button
          :aria-pressed="!stage"
          @click="
            stage = '';
            contextId = '';
          "
        >
          전체 로그
        </button>
        <button
          v-for="item in stages"
          :key="item.id"
          :aria-pressed="stage === item.id"
          :disabled="!item.events.length"
          @click="
            stage = item.id;
            contextId = '';
            electionOnly = false;
            query = '';
            source = '';
            problemsOnly = false;
          "
        >
          <strong>{{ item.label }}</strong
          ><small>{{
            item.events.length ? `${item.events.length} events` : "기록 없음"
          }}</small>
        </button>
      </nav>
      <div class="role-help">
        <HelpLabel v-bind="logRoles.controller" />
        <HelpLabel v-bind="logRoles.agent" />
        <HelpLabel
          label="단계 결과"
          help="각 행의 결과는 해당 단계에만 적용됩니다. 후보 선정이나 승격 완료만으로 서비스가 재개되었다고 판단하지 않습니다. 원본 코드와 오류 메시지는 로그 상세에 보존합니다."
        />
      </div>
      <div class="toolbar">
        <input
          v-model="query"
          type="search"
          aria-label="전환 로그 검색"
          placeholder="메시지, 이벤트, 인스턴스 ID 검색"
          :disabled="!!contextId"
        />
        <select v-model="source" aria-label="로그 출처" :disabled="!!contextId">
          <option value="">모든 출처</option>
          <option value="CONTROLLER">Controller</option>
          <option value="AGENT">Agent</option>
        </select>
        <label
          ><input
            v-model="problemsOnly"
            type="checkbox"
            :disabled="!!contextId"
          />
          중단·점검</label
        >
        <label
          ><input
            v-model="electionOnly"
            type="checkbox"
            :disabled="!!contextId"
          />
          후보 선정</label
        >
        <span class="count"
          >{{ visibleLogs.length }} / {{ logs.length }}건</span
        >
      </div>
      <div v-if="contextId" class="context-bar">
        앞뒤 로그 <button @click="contextId = ''">검색 결과로 돌아가기</button>
      </div>
      <p v-if="error" role="alert" class="problem">
        전환 기록 조회 실패: {{ error }}
      </p>
      <p v-else-if="loading && !currentTimeline" role="status">로그 조회 중…</p>
      <div class="explorer" v-else>
        <div class="log-list" aria-label="전환 로그 목록">
          <div class="columns">
            <span
              title="출처별 시각 · 서로 다른 시계 간 소요 시간은 계산하지 않습니다"
              >시각</span
            ><span>실행 주체</span
            ><span>단계 결과 / 수행 내용 / 원본 메시지</span>
          </div>
          <button
            v-for="event in visibleLogs"
            :key="event.id"
            class="log-row"
            :class="{
              selected: active?.id === event.id,
              problem: isProblem(event),
            }"
            :aria-pressed="active?.id === event.id"
            @click="selectedEventId = event.id"
          >
            <time :datetime="event.occurredAt ?? undefined">{{
              time(event.occurredAt)
            }}</time>
            <span class="source">{{ sourceLabel(event.evidenceSource) }}</span>
            <span class="message"
              ><span class="status">{{ statusLabel(event.status) }}</span>
              <strong>{{ eventTitle(event.phase) }}</strong
              ><span class="event-description">{{
                eventDescription(event)
              }}</span
              ><span v-if="event.reason" class="reason">{{
                event.reason
              }}</span></span
            >
          </button>
          <p v-if="!visibleLogs.length" class="empty">
            {{
              logs.length
                ? "검색 결과가 없습니다."
                : "기록된 이벤트가 없습니다."
            }}
          </p>
        </div>
        <aside aria-label="선택한 로그 상세">
          <template v-if="active">
            <div class="detail-heading">
              <h3>{{ eventTitle(active.phase) }}</h3>
              <button @click="contextId = active.id">앞뒤 로그</button>
            </div>
            <p class="event-description">
              {{ statusLabel(active.status) }} · {{ eventDescription(active) }}
            </p>
            <p v-if="active.reason" class="detail-message">
              {{ active.reason }}
            </p>
            <button class="field-filter" @click="filterPhase">
              이 이벤트로 필터
            </button>
            <dl>
              <template v-for="(value, key) in eventFields" :key="key"
                ><dt>
                  {{ evidenceLabels[key] ?? key
                  }}<small v-if="evidenceLabels[key]"> · {{ key }}</small>
                </dt>
                <dd>{{ fieldValue(value) }}</dd></template
              >
            </dl>
          </template>
          <h3>전환 결과 근거</h3>
          <small v-if="currentTimeline?.evidenceRecordedAt"
            >수신 {{ time(currentTimeline.evidenceRecordedAt, true) }}</small
          >
          <dl>
            <template v-for="(value, key) in runFields" :key="key"
              ><dt>
                {{ evidenceLabels[key] ?? key
                }}<small v-if="evidenceLabels[key]"> · {{ key }}</small>
              </dt>
              <dd>{{ fieldValue(value) }}</dd></template
            >
          </dl>
        </aside>
      </div>
      <p v-if="currentTimeline?.coverage === 'LEGACY'" class="legacy">
        이전 이력: 일부 이벤트 미기록
      </p>
    </template>
  </section>
</template>
<style scoped>
.role-help {
  display: flex;
  gap: 20px;
  padding: 14px 20px;
  font-size: 12px;
}
.event-description {
  display: block;
  margin: 4px 0;
  color: #595959;
  font: 12px/1.6 sans-serif;
}

.transition-route {
  display: flex;
  flex-wrap: wrap;
  gap: 16px;
  align-items: center;
  padding: 0 20px 20px;
  font-size: 12px;
  color: #666;
}
.transition-route span {
  display: grid;
  gap: 6px;
  min-width: 0;
}
.transition-route code {
  color: #262626;
  overflow-wrap: anywhere;
}
.stage-navigation {
  display: flex;
  overflow: auto;
  border-block: 1px solid #dedede;
  padding: 14px 20px;
  gap: 8px;
}
.stage-navigation button {
  display: grid;
  gap: 6px;
  min-width: 105px;
  padding: 12px !important;
  text-align: left;
}
.stage-navigation button[aria-pressed="true"] {
  background: #262626;
  color: #fff;
  border-color: #262626;
}
.stage-navigation button[aria-pressed="true"] small {
  color: #ddd;
}
.stage-navigation button:disabled {
  color: #999;
  cursor: default;
}

.transition-logs {
  background: #fff;
  border: 1px solid #dedede;
  border-radius: 10px;
  overflow: hidden;
}
header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 20px;
}
h2 {
  font-size: 18px;
  margin: 0;
}
h3 {
  font-size: 12px;
  margin: 0;
  overflow-wrap: anywhere;
}
select,
input[type="search"] {
  min-height: 36px;
  border: 1px solid #d4d4d4;
  border-radius: 5px;
  background: white;
  padding: 7px 9px;
  max-width: 100%;
}
.toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
  padding: 12px 20px;
  border-top: 1px solid #e5e5e5;
}
.toolbar input[type="search"] {
  flex: 1;
  min-width: 220px;
}
.toolbar label {
  font-size: 12px;
  white-space: nowrap;
}
.count,
small {
  font-size: 11px;
  color: #737373;
}
.explorer {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 350px;
  border-top: 1px solid #dedede;
}
.log-list {
  max-height: 610px;
  overflow: auto;
}
.columns,
.log-row {
  display: grid;
  grid-template-columns: 100px 76px minmax(0, 1fr);
  gap: 10px;
}
.columns {
  position: sticky;
  top: 0;
  padding: 10px 14px;
  background: #f5f5f5;
  color: #525252;
  font-size: 11px;
  z-index: 1;
}
.log-row {
  width: 100%;
  text-align: left;
  border: 0;
  border-bottom: 1px solid #ededed;
  border-left: 3px solid transparent;
  border-radius: 0;
  background: white;
  padding: 12px 11px;
  color: #404040;
  cursor: pointer;
  font:
    11px/1.6 ui-monospace,
    SFMono-Regular,
    Menlo,
    monospace;
}
.log-row:hover {
  background: #fafafa;
}
.log-row.selected {
  background: #f2f2f2;
  border-left-color: #303030;
}
.log-row.problem {
  color: #a12622;
}
.message {
  min-width: 0;
  overflow-wrap: anywhere;
}
.status {
  font-size: 10px;
  color: #737373;
  margin-right: 7px;
}
.problem .status {
  color: #a12622;
}
.reason {
  white-space: pre-wrap;
  display: block;
  margin-top: 3px;
}
aside {
  background: #fafafa;
  border-left: 1px solid #dedede;
  padding: 16px;
  max-height: 610px;
  overflow: auto;
}
.detail-heading {
  display: flex;
  align-items: start;
  gap: 8px;
  justify-content: space-between;
}
button:not(.log-row) {
  background: white;
  border: 1px solid #d4d4d4;
  border-radius: 4px;
  padding: 5px 8px;
  cursor: pointer;
  font-size: 11px;
  white-space: nowrap;
}
.detail-message {
  font:
    12px/1.6 ui-monospace,
    monospace;
  overflow-wrap: anywhere;
}
.field-filter {
  margin-top: 10px;
}
dl {
  margin: 12px 0 24px;
  font:
    11px/1.6 ui-monospace,
    monospace;
}
dt {
  color: #737373;
  margin-top: 9px;
}
dd {
  margin: 1px 0 0;
  overflow-wrap: anywhere;
  white-space: pre-wrap;
  color: #262626;
}
.context-bar {
  padding: 8px 20px;
  background: #f2f2f2;
  display: flex;
  gap: 16px;
  align-items: center;
  font-size: 12px;
}
.problem {
  color: #a12622;
}
.empty {
  padding: 24px;
  font-size: 13px;
  color: #737373;
}
.legacy {
  padding: 0 20px;
  font-size: 11px;
  color: #737373;
}
button:focus-visible,
select:focus-visible,
input:focus-visible,
a:focus-visible {
  outline: 2px solid #303030;
  outline-offset: -2px;
}
@media (max-width: 1100px) {
  .explorer {
    grid-template-columns: minmax(0, 1fr);
  }
  aside {
    border-left: 0;
    border-top: 1px solid #dedede;
    max-height: 400px;
  }
}
@media (max-width: 600px) {
  .columns,
  .log-row {
    grid-template-columns: 85px minmax(0, 1fr);
  }
  .columns span:nth-child(2),
  .source {
    display: none;
  }
}
</style>
