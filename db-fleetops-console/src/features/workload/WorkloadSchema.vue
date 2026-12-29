<script setup lang="ts">
import type { Schema } from "./types";
import { isGenerated } from "./workloadForm";
defineProps<{ schema: Schema; basic?: boolean }>();
</script>
<template>
  <div>
    <p>
      <strong>{{ schema.databaseName }}.{{ schema.tableName }}</strong> ·
      <template v-if="schema.engine">{{ schema.engine }} · </template>
      {{ schema.columns.length }}개 컬럼
    </p>
    <ul class="error">
      <li v-for="reason in schema.blockedReasons" :key="reason">
        {{ reason }}
      </li>
    </ul>
    <div class="table-scroll">
      <table>
        <thead>
          <tr>
            <th>컬럼</th>
            <th>타입</th>
            <th v-if="!basic">NULL</th>
            <th v-if="!basic">기본값</th>
            <th v-if="!basic">추가 속성</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="c in schema.columns" :key="c.name">
            <td>
              <strong>{{ c.name }}</strong
              ><small
                v-if="
                  schema.indexes.some(
                    (i) => i.unique && i.columns.includes(c.name),
                  )
                "
                class="key-tag"
                >{{
                  schema.indexes.some(
                    (i) => i.name === "PRIMARY" && i.columns.includes(c.name),
                  )
                    ? "PK"
                    : "UNIQUE"
                }}</small
              >
            </td>
            <td>{{ c.columnType }}</td>
            <td v-if="!basic">{{ c.nullable ? "허용" : "불가" }}</td>
            <td v-if="!basic">{{ c.defaultValue ?? "없음" }}</td>
            <td v-if="!basic">
              {{ c.extra }} {{ isGenerated(c) ? "· 입력 제외" : "" }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <details v-if="!basic">
      <summary>인덱스·제약·트리거</summary>
      <p>
        스키마 fingerprint <code>{{ schema.fingerprint }}</code>
      </p>
      <ul>
        <li v-for="index in schema.indexes" :key="index.name">
          {{ index.name }}: {{ index.columns.join(", ") }}
          {{ index.unique ? "(UNIQUE)" : "" }}
        </li>
        <li v-for="check in schema.checks" :key="check.name">
          {{ check.name }}: {{ check.clause }}
        </li>
        <li v-for="trigger in schema.triggers" :key="trigger.name">
          {{ trigger.name }} ({{ trigger.event }}): {{ trigger.statement }}
        </li>
      </ul>
    </details>
  </div>
</template>
<style scoped>
.table-scroll {
  max-height: 280px;
  overflow: auto;
}
table {
  border-collapse: collapse;
  width: 100%;
  font-size: 13px;
}
th,
td {
  padding: 10px;
  text-align: left;
  border-bottom: 1px solid var(--border, #ddd);
  white-space: nowrap;
}
.error {
  color: var(--danger, #b42318);
}
code {
  overflow-wrap: anywhere;
}
th {
  background: var(--background, #fafafa);
  color: var(--text-muted, #737373);
  font-size: 12px;
}
.key-tag {
  margin-left: 8px;
  padding: 2px 5px;
  border-radius: 3px;
  background: #f2f2f2;
  color: #333333;
  font-size: 10px;
}
summary {
  font-size: 12px;
  cursor: pointer;
  padding: 8px 0;
}
details {
  margin-top: 16px;
}
</style>
