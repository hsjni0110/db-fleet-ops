<script setup lang="ts">
import { computed } from "vue";
import type { NodeTelemetry } from "../nodeTelemetry";
import { metricBytes, metricNumber } from "../nodeTelemetry";
import {
  defaultLoadThresholds,
  loadStyle,
  usagePercent,
  type LoadThresholds,
} from "../loadIntensity";
const props = defineProps<{
  metrics?: NodeTelemetry;
  share?: number | null;
  thresholds?: LoadThresholds;
}>();
const limits = computed(() => props.thresholds ?? defaultLoadThresholds());
const memoryPercent = computed(() =>
  usagePercent(props.metrics?.memoryBytes, props.metrics?.memoryLimitBytes),
);
const bar = (value: number | null | undefined) =>
  `${Math.min(100, Math.max(0, value ?? 0))}%`;
</script>
<template>
  <div class="node-load">
    <div class="resources">
      <section
        class="metric"
        :style="loadStyle(metrics?.cpuPercent, limits.cpu)"
        title="CPU 100%는 코어 하나의 사용량입니다."
      >
        <h4>CPU</h4>
        <strong
          >{{ metricNumber(metrics?.cpuPercent)
          }}<small v-if="metrics?.cpuPercent != null">%</small></strong
        >
        <span class="meter"
          ><span :style="{ width: bar(metrics?.cpuPercent) }"
        /></span>
      </section>
      <section class="metric" :style="loadStyle(memoryPercent, limits.memory)">
        <h4>메모리</h4>
        <strong
          >{{ metricNumber(memoryPercent)
          }}<small v-if="memoryPercent != null">%</small></strong
        >
        <span class="meter"
          ><span :style="{ width: bar(memoryPercent) }"
        /></span>
      </section>
    </div>
    <p class="memory-size">
      {{ metricBytes(metrics?.memoryBytes) }} /
      {{ metricBytes(metrics?.memoryLimitBytes) }}
    </p>
    <section class="io-section" aria-label="Disk I/O">
      <h4 class="group-title">Disk I/O</h4>
      <div class="resources">
        <div
          class="metric"
          :style="
            loadStyle(
              metrics?.diskReadBytesPerSecond == null
                ? null
                : metrics.diskReadBytesPerSecond / 1048576,
              limits.read,
            )
          "
        >
          <h4>Disk Read</h4>
          <strong
            >{{ metricBytes(metrics?.diskReadBytesPerSecond)
            }}<small v-if="metrics?.diskReadBytesPerSecond != null"
              >/s</small
            ></strong
          >
        </div>
        <div
          class="metric"
          :style="
            loadStyle(
              metrics?.diskWriteBytesPerSecond == null
                ? null
                : metrics.diskWriteBytesPerSecond / 1048576,
              limits.write,
            )
          "
        >
          <h4>Disk Write</h4>
          <strong
            >{{ metricBytes(metrics?.diskWriteBytesPerSecond)
            }}<small v-if="metrics?.diskWriteBytesPerSecond != null"
              >/s</small
            ></strong
          >
        </div>
      </div>
    </section>
    <section
      class="metric queries"
      :style="loadStyle(metrics?.selectPerSecond, limits.select)"
      title="MySQL Com_select 증가량. 직접 접속·모니터링 SQL을 포함합니다. 비율은 표시 노드 간 SELECT 처리 비율입니다."
    >
      <h4>SELECT/s</h4>
      <strong>{{ metricNumber(metrics?.selectPerSecond) }}</strong
      ><span v-if="share != null" class="share"
        >{{ metricNumber(share, 0) }}%</span
      >
      <span class="meter"><span :style="{ width: bar(share) }" /></span>
    </section>
  </div>
</template>
<style scoped>
.node-load {
  margin-top: 10px;
  padding-top: 10px;
  border-top: 1px solid #e5e5e5;
}
.resources {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
}
.metric {
  min-width: 0;
  border: 1px solid var(--load-border, #e5e5e5);
  border-radius: 5px;
  padding: 9px;
  background: var(--load-background, #fafafa);
  color: var(--load-ink, #333);
  transition:
    background-color 0.3s,
    border-color 0.3s;
}
h4 {
  font-size: 10px;
  font-weight: 500;
  margin: 0 0 6px;
  color: inherit;
}
strong {
  display: block;
  font:
    600 16px ui-monospace,
    monospace;
  white-space: nowrap;
}
small {
  font:
    10px ui-monospace,
    monospace;
}
.meter {
  display: block;
  height: 4px;
  border-radius: 2px;
  background: #e5e5e5;
  margin-top: 7px;
  overflow: hidden;
}
.meter > span {
  display: block;
  height: 100%;
  background: var(--load-fill, #64748b);
  transition:
    width 0.3s,
    background-color 0.3s;
}
.memory-size {
  text-align: right;
  color: #737373;
  font:
    10px ui-monospace,
    monospace;
  margin: 6px 0 0;
}
.io-section {
  padding: 10px 0;
  margin: 10px 0;
  border-block: 1px solid #e5e5e5;
}
.group-title {
  color: #737373;
  margin-bottom: 7px;
}
.io-section strong {
  font-size: 12px;
}
.queries {
  display: grid;
  grid-template-columns: 1fr auto auto;
  gap: 0 8px;
  align-items: baseline;
}
.queries h4 {
  margin: 0;
}
.queries .meter {
  grid-column: 1/-1;
}
.share {
  font-size: 10px;
}
@media (prefers-reduced-motion: reduce) {
  .metric,
  .meter > span {
    transition: none;
  }
}
</style>
