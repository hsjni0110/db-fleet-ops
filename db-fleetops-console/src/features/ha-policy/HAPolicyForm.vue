<script setup lang="ts">
import { useId } from "vue";
import type { HAConfiguration } from "../../api/clusterApi";
import { strategyOptions } from "./haPolicyForm";
const props = defineProps<{
  modelValue: HAConfiguration;
  disabled?: boolean;
  failureConfirmed?: boolean;
}>();
const emit = defineEmits<{ "update:modelValue": [value: HAConfiguration] }>();
const id = useId();
function update<K extends keyof HAConfiguration>(
  key: K,
  value: HAConfiguration[K],
) {
  emit("update:modelValue", {
    ...props.modelValue,
    [key]: value,
    ...(key === "strategy" ? { dataLossAccepted: false } : {}),
  });
}
const timings = [
  {
    key: "intervalMillis",
    label: "헬스 체크 주기 (ms)",
    min: 1000,
    max: 3600000,
  },
  { key: "sqlTimeoutMillis", label: "SQL 타임아웃 (ms)", min: 1, max: 10000 },
  {
    key: "freshnessMillis",
    label: "헬스 체크 유효 시간 (ms)",
    min: 1001,
    max: 3600000,
  },
  {
    key: "failureThreshold",
    label: "장애 임계값 (연속 실패)",
    min: 1,
    max: 64,
  },
  {
    key: "recoveryThreshold",
    label: "복구 임계값 (연속 성공)",
    min: 1,
    max: 64,
  },
] as const;
</script>
<template>
  <fieldset class="policy-form" :disabled="disabled">
    <legend>HA 정책</legend>
    <label class="check"
      ><input
        type="checkbox"
        :checked="modelValue.enabled"
        @change="update('enabled', ($event.target as HTMLInputElement).checked)"
      />자동 Failover</label
    >
    <p v-if="!modelValue.enabled" class="hint">
      장애 감지만 수행합니다. Replica를 자동 승격하지 않습니다.
    </p>
    <label :for="`${id}-strategy`">전환 전략</label>
    <select
      :id="`${id}-strategy`"
      :value="modelValue.strategy"
      @change="
        update(
          'strategy',
          ($event.target as HTMLSelectElement)
            .value as HAConfiguration['strategy'],
        )
      "
    >
      <option
        v-for="option in strategyOptions"
        :key="option.value"
        :value="option.value"
      >
        {{ option.label }}
      </option>
    </select>
    <p class="hint">
      {{
        strategyOptions.find((option) => option.value === modelValue.strategy)
          ?.description
      }}
    </p>
    <div v-if="modelValue.strategy === 'BEST_EFFORT'" class="risk">
      <p>
        성공 응답을 받은 트랜잭션도 유실될 수 있습니다. 원본의 최종 GTID와
        유실량은 확인할 수 없습니다. Fencing을 확인하지 못하면 승격하지
        않습니다.
      </p>
      <label class="check"
        ><input
          type="checkbox"
          :checked="modelValue.dataLossAccepted"
          @change="
            update(
              'dataLossAccepted',
              ($event.target as HTMLInputElement).checked,
            )
          "
        />데이터 유실 가능성을 이해하고 동의합니다.</label
      >
    </div>
    <p v-if="failureConfirmed" role="status" class="risk">
      현재 장애가 감지됐습니다. 자동 Failover를 활성화하거나 전략을 변경하면 새
      전환이 시작될 수 있습니다.
    </p>
    <details>
      <summary>헬스 체크 설정</summary>
      <div class="timings">
        <label
          v-for="field in timings"
          :key="field.key"
          :for="`${id}-${field.key}`"
          >{{ field.label }}
          <input
            :id="`${id}-${field.key}`"
            type="number"
            :min="field.min"
            :max="field.max"
            step="1"
            :value="modelValue[field.key]"
            @input="
              update(
                field.key,
                Number(($event.target as HTMLInputElement).value),
              )
            "
          />
        </label>
      </div>
    </details>
    <p class="hint">
      Switchover·PITR 검증 조건과 최대 30초 전환 실행 제한은 유지됩니다.
    </p>
  </fieldset>
</template>
<style scoped>
.policy-form {
  display: grid;
  gap: 12px;
  border: 0;
  padding: 0;
  margin: 0;
  min-width: 0;
}
legend {
  font-weight: 600;
  margin-bottom: 16px;
}
label,
summary {
  font-size: 14px;
}
.check {
  display: flex;
  gap: 8px;
  align-items: flex-start;
}
.check input {
  margin-top: 3px;
}
select,
input[type="number"] {
  padding: 9px;
  border: 1px solid #cbd5e1;
  border-radius: 6px;
  font: inherit;
  background: white;
}
.hint {
  font-size: 13px;
  color: #64748b;
  line-height: 1.6;
  margin: 0;
}
.risk {
  padding: 12px;
  background: #fff7ed;
  border: 1px solid #fed7aa;
  border-radius: 6px;
  font-size: 13px;
  line-height: 1.7;
  margin: 0;
}
.risk p {
  margin: 0 0 12px;
}
.timings {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px;
  margin-top: 16px;
}
.timings label {
  display: grid;
  gap: 6px;
}
.timings input {
  width: 100%;
  box-sizing: border-box;
}
@media (max-width: 600px) {
  .timings {
    grid-template-columns: 1fr;
  }
}
</style>
