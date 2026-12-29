<script setup lang="ts">
import { computed } from "vue";
import type { Replica } from "../../../api/clusterApi";
import type { TransitionTimeline } from "../types";
import { gtidProgress } from "../gtidProgress";
import { countGtidTransactions, gtidCompletion } from "../gtidCount";
const props = defineProps<{
  replicas: Replica[];
  primaryId: string;
  stale: boolean;
  elapsedMillis: number;
  timeline: TransitionTimeline | null;
}>();
const rows = computed(() =>
  props.replicas
    .filter(
      (replica) => !["PRIMARY", "STOPPED", "RETIRED"].includes(replica.state),
    )
    .map((replica) => ({
      replica,
      progress: gtidProgress(
        replica,
        props.primaryId,
        props.stale,
        props.elapsedMillis,
      ),
    })),
);
const fields = {
  primary: "Primary executed",
  received: "Replica received",
  executed: "Replica executed",
  unreceived: "미수신 GTID",
  pending: "수신 후 적용 대기 GTID",
  missing: "Primary 대비 미적용 GTID",
  errant: "Errant GTID",
} as const;
function display(value: string | null) {
  return value === null ? "미기록" : value === "" ? "없음" : value;
}
function completion(progress: ReturnType<typeof gtidProgress>) {
  return gtidCompletion(
    progress.primary,
    progress.missing,
    progress.errant,
    progress.current,
  );
}
function count(value: string | null, current: boolean) {
  const result = current ? countGtidTransactions(value) : null;
  return result === null ? "미확인" : `${result.toLocaleString("ko-KR")}건`;
}
</script>
<template>
  <section class="replication-progress" aria-label="GTID 복제 진행">
    <header>
      <h2>GTID 복제 진행</h2>
      <span>5초 간격</span>
    </header>
    <p v-if="!rows.length">관측할 Replica가 없습니다.</p>
    <article v-for="{ replica, progress } in rows" :key="replica.instanceId">
      <div class="replica-heading">
        <strong>{{ progress.status }}</strong>
        <time>{{
          replica.observedAt
            ? new Date(replica.observedAt).toLocaleString("ko-KR")
            : "관측 없음"
        }}</time>
      </div>
      <div v-if="completion(progress)" class="completion">
        <div>
          <strong>{{ completion(progress)!.percent }}<small>%</small></strong
          ><span
            >{{ completion(progress)!.applied.toLocaleString("ko-KR") }} /
            {{ completion(progress)!.total.toLocaleString("ko-KR") }} 트랜잭션
            적용</span
          >
        </div>
        <progress
          :value="completion(progress)!.percent"
          max="100"
          aria-label="관측한 Primary GTID 대비 적용률"
        />
      </div>
      <p v-else class="unavailable">현재 적용률 확인 불가</p>
      <div class="pipeline" aria-label="복제 단계별 미처리 트랜잭션">
        <div>
          <span>Primary → Replica</span
          ><strong>{{ count(progress.unreceived, progress.current) }}</strong
          ><small>미수신</small>
        </div>
        <div>
          <span>Relay log → 적용</span
          ><strong>{{ count(progress.pending, progress.current) }}</strong
          ><small>적용 대기</small>
        </div>
        <div>
          <span>Primary 대비</span
          ><strong>{{ count(progress.missing, progress.current) }}</strong
          ><small>전체 미적용</small>
        </div>
      </div>
      <pre v-if="replica.observation.error" class="probe-error">{{
        replica.observation.error
      }}</pre>
      <details class="raw-gtid">
        <summary>
          {{
            progress.current ? "GTID 원문" : "마지막 관측 GTID · 현재 비교 불가"
          }}
        </summary>
        <dl>
          <template v-for="(label, key) in fields" :key="key"
            ><dt>{{ label }}</dt>
            <dd>{{ display(progress[key]) }}</dd></template
          >
        </dl>
      </details>
    </article>
    <details v-if="timeline?.evidence" class="final-gtid">
      <summary>전환 시점 GTID</summary>
      <code>{{ timeline.evidence.finalGtid || "최종 GTID 미확보" }}</code
      ><span
        >적용 검증:
        {{
          timeline.evidence.finalGtidIncluded === true ? "확인" : "미확인"
        }}</span
      >
    </details>
  </section>
</template>
<style scoped>
.replication-progress {
  background: #fff;
  border: 1px solid #dedede;
  border-radius: 8px;
  padding: 24px;
  min-width: 0;
}
header,
.replica-heading {
  display: flex;
  gap: 16px;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
}
h2 {
  font-size: 17px;
  margin: 0;
}
header span,
time {
  color: #737373;
  font-size: 12px;
}
article {
  margin-top: 20px;
  border-top: 1px solid #e5e5e5;
  padding-top: 20px;
}
.replica-heading {
  font-size: 13px;
}
.completion {
  margin: 24px 0;
}
.completion > div {
  display: flex;
  align-items: baseline;
  gap: 18px;
  flex-wrap: wrap;
}
.completion strong {
  font-size: 32px;
  letter-spacing: -1px;
  font-variant-numeric: tabular-nums;
}
.completion strong small {
  font-size: 16px;
  margin-left: 4px;
}
.completion span {
  font-size: 13px;
  color: #666;
}
progress {
  display: block;
  width: 100%;
  height: 8px;
  margin-top: 12px;
  accent-color: #333;
}
progress::-webkit-progress-bar {
  background: #e5e5e5;
  border-radius: 2px;
}
progress::-webkit-progress-value {
  background: #333;
  border-radius: 2px;
}
.pipeline {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  border: 1px solid #dedede;
  border-radius: 6px;
  margin: 20px 0;
}
.pipeline > div {
  padding: 18px;
  display: grid;
  gap: 8px;
  min-width: 0;
}
.pipeline > div + div {
  border-left: 1px solid #dedede;
}
.pipeline span,
.pipeline small {
  font-size: 12px;
  color: #666;
}
.pipeline strong {
  font-size: 24px;
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.unavailable {
  margin: 24px 0;
  color: #666;
  font-size: 14px;
}
summary {
  cursor: pointer;
  font-size: 12px;
  padding: 8px 0;
}
dl {
  display: grid;
  grid-template-columns: 180px minmax(0, 1fr);
  gap: 14px;
  font-size: 12px;
  padding: 16px;
  background: #fafafa;
}
dt {
  color: #666;
}
dd {
  margin: 0;
  white-space: pre-wrap;
  font-family: ui-monospace, monospace;
  overflow-wrap: anywhere;
}
.probe-error {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  font:
    12px/1.6 ui-monospace,
    monospace;
  color: #a12622;
}
.final-gtid {
  border-top: 1px solid #dedede;
  margin-top: 16px;
  padding-top: 12px;
}
.final-gtid code,
.final-gtid span {
  display: block;
  font-size: 12px;
  margin: 8px 0;
  overflow-wrap: anywhere;
}
@media (max-width: 600px) {
  .pipeline {
    grid-template-columns: 1fr;
  }
  .pipeline > div + div {
    border-left: 0;
    border-top: 1px solid #dedede;
  }
  dl {
    grid-template-columns: 1fr;
  }
}
</style>
