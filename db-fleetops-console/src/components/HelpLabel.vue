<script setup lang="ts">
import { useId } from "vue";
/** 용어 오른쪽 도움말을 마우스 오버와 키보드 포커스로 표시합니다. */
defineProps<{ label: string; help: string }>();
const id = useId();
</script>
<template>
  <span class="help-label">
    <span>{{ label }}</span>
    <span class="help-anchor">
      <button
        type="button"
        :aria-label="`${label} 설명`"
        :aria-describedby="id"
      >
        ?
      </button>
      <span :id="id" role="tooltip" class="tooltip">{{ help }}</span>
    </span>
  </span>
</template>
<style scoped>
.help-label {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.help-anchor {
  position: relative;
  display: inline-flex;
}
button {
  width: 17px;
  height: 17px;
  border: 1px solid #a8a8a8;
  border-radius: 50%;
  background: #fff;
  color: #666;
  padding: 0;
  font: 11px/15px sans-serif;
  cursor: help;
}
button:focus-visible {
  outline: 2px solid #444;
  outline-offset: 2px;
}
.tooltip {
  visibility: hidden;
  opacity: 0;
  position: absolute;
  z-index: 20;
  bottom: calc(100% + 8px);
  left: -12px;
  width: min(280px, 70vw);
  padding: 10px 12px;
  background: #262626;
  color: #fff;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 400;
  line-height: 1.6;
  text-align: left;
  white-space: normal;
  overflow-wrap: anywhere;
  box-shadow: 0 3px 12px #0002;
}
.help-anchor:hover .tooltip,
.help-anchor:focus-within .tooltip {
  visibility: visible;
  opacity: 1;
}
</style>
