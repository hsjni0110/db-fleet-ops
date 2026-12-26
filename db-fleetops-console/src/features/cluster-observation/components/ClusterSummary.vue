<script setup lang="ts">
import type { HAStatus, Cluster } from "../../../api/clusterApi";
import { stateLabel } from "../observationViewModel";
defineProps<{
  ha: HAStatus | null;
  cluster: Cluster;
  stale: boolean;
  receivedAt: number | null;
}>();
</script>
<template>
  <section aria-label="HA 상태 요약" class="summary">
    <article>
      <span>HA 상태</span
      ><strong>{{
        stale || !ha ? "상태 확인 불가" : stateLabel(ha.assessment.state)
      }}</strong>
      <p v-if="stale || !ha || ha.assessment.state !== 'HEALTHY'">
        {{
          stale
            ? "헬스 체크 결과 없음 또는 만료"
            : (ha?.assessment.reason ?? "헬스 체크 결과 없음")
        }}
      </p>
    </article>
    <article>
      <span>자동 Failover</span
      ><strong>{{
        !ha ? "미확인" : ha.policy.enabled ? "활성" : "비활성"
      }}</strong>
      <p v-if="ha && !ha.policy.enabled">
        장애를 감지해도 자동 전환하지 않습니다.
      </p>
    </article>
    <article>
      <span>현재 Primary</span
      ><strong class="identity" :title="cluster.primaryInstanceId">{{
        cluster.primaryInstanceId
      }}</strong>
      <p>토폴로지 버전 {{ cluster.topologyVersion }}</p>
    </article>
    <article>
      <span>마지막 갱신</span
      ><strong>{{
        receivedAt ? new Date(receivedAt).toLocaleTimeString() : "조회 전"
      }}</strong>
      <p>갱신 주기 5초</p>
    </article>
  </section>
</template>
<style scoped>
.summary {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
}
article {
  background: #fff;
  border: 1px solid #d9e1ea;
  border-radius: 10px;
  padding: 18px;
}
span {
  color: #526174;
  font-size: 12px;
}
strong {
  display: block;
  margin: 10px 0;
  font-size: 19px;
  color: #1e293b;
}
.identity {
  font: 14px monospace;
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
  margin: 15px 0;
}
p {
  font-size: 12px;
  line-height: 1.6;
  color: #64748b;
  margin: 0;
}
@media (max-width: 1100px) {
  .summary {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 600px) {
  .summary {
    grid-template-columns: 1fr;
  }
}
</style>
