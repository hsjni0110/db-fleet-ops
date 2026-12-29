<script setup lang="ts">
import { computed, ref, watch } from "vue";
import {
  defaultLoadThresholds,
  thresholdValid,
  type LoadThresholds,
} from "../loadIntensity";
const props = defineProps<{ clusterId: string }>();
const emit = defineEmits<{ change: [value: LoadThresholds] }>();
const draft = ref(defaultLoadThresholds());
const message = ref("");
const fields = [
  { key: "cpu", label: "CPU", unit: "% (코어당)" },
  { key: "memory", label: "메모리", unit: "%" },
  { key: "read", label: "Disk Read", unit: "MiB/s" },
  { key: "write", label: "Disk Write", unit: "MiB/s" },
  { key: "select", label: "SELECT/s", unit: "회/초" },
] as const;
const valid = computed(() => Object.values(draft.value).every(thresholdValid));
const storageKey = () => `fleetops:load-colors:${props.clusterId}`;
watch(
  () => props.clusterId,
  () => {
    draft.value = defaultLoadThresholds();
    message.value = "";
    try {
      if (typeof localStorage !== "undefined") {
        const saved = JSON.parse(localStorage.getItem(storageKey()) ?? "null");
        if (
          saved &&
          fields.every(({ key }) => saved[key] && thresholdValid(saved[key]))
        ) {
          for (const { key } of fields)
            draft.value[key] = {
              warning: saved[key].warning,
              critical: saved[key].critical,
            };
        }
      }
    } catch {
      /* 손상된 브라우저 설정은 기본값으로 표시한다. */
    }
    emit("change", JSON.parse(JSON.stringify(draft.value)));
  },
  { immediate: true },
);
function input(
  key: keyof LoadThresholds,
  level: "warning" | "critical",
  event: Event,
) {
  const value = (event.target as HTMLInputElement).value;
  draft.value[key][level] = value === "" ? null : Number(value);
  message.value = "";
}
function apply() {
  if (!valid.value) return;
  const value = JSON.parse(JSON.stringify(draft.value)) as LoadThresholds;
  emit("change", value);
  try {
    localStorage.setItem(storageKey(), JSON.stringify(value));
    message.value = "적용됨";
  } catch {
    message.value = "현재 탭에 적용됨 · 브라우저 저장 불가";
  }
}
</script>
<template>
  <details class="color-settings">
    <summary>색상 기준</summary>
    <form @submit.prevent="apply">
      <p>
        이 브라우저에 저장됩니다. 빈 기준은 중립색이며 HA 정책에 영향을 주지
        않습니다.
      </p>
      <div class="threshold-grid">
        <span>지표</span><span>주의</span><span>위험</span>
        <template v-for="field in fields" :key="field.key"
          ><label
            >{{ field.label }} <small>{{ field.unit }}</small></label
          >
          <input
            :aria-label="`${field.label} 주의 기준`"
            type="number"
            min="0.01"
            step="any"
            placeholder="미설정"
            :value="draft[field.key].warning"
            @input="input(field.key, 'warning', $event)"
          />
          <input
            :aria-label="`${field.label} 위험 기준`"
            type="number"
            min="0.01"
            step="any"
            placeholder="미설정"
            :value="draft[field.key].critical"
            @input="input(field.key, 'critical', $event)"
          />
        </template>
      </div>
      <p v-if="!valid" role="alert">
        두 기준을 모두 비우거나, 0 &lt; 주의 &lt; 위험으로 입력하세요.
      </p>
      <footer>
        <span role="status">{{ message }}</span
        ><button :disabled="!valid" type="submit">적용</button>
      </footer>
    </form>
  </details>
</template>
<style scoped>
.color-settings {
  padding: 0 24px 14px;
  font-size: 12px;
}
summary {
  cursor: pointer;
  color: #555;
  width: max-content;
}
form {
  max-width: 480px;
  padding: 16px;
  margin-top: 10px;
  border: 1px solid #ddd;
  border-radius: 6px;
  background: #fafafa;
}
p {
  font-size: 11px;
  line-height: 1.6;
  color: #666;
  margin: 0 0 12px;
}
.threshold-grid {
  display: grid;
  grid-template-columns: 1.2fr 1fr 1fr;
  gap: 10px;
  align-items: center;
}
label {
  font-size: 12px;
}
small {
  display: block;
  color: #777;
  font-size: 10px;
  margin-top: 3px;
}
input {
  width: 100%;
  min-width: 0;
  box-sizing: border-box;
  padding: 7px;
  border: 1px solid #ccc;
  border-radius: 4px;
  font: inherit;
}
footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 12px;
  font-size: 11px;
}
button {
  background: #333;
  color: white;
  border: 0;
  border-radius: 4px;
  padding: 8px 14px;
  cursor: pointer;
}
button:disabled {
  opacity: 0.4;
}
input:focus-visible,
summary:focus-visible,
button:focus-visible {
  outline: 2px solid #444;
  outline-offset: 2px;
}
</style>
