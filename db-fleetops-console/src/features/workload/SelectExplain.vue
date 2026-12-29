<script setup lang="ts">
defineProps<{ plan?: Record<string, string | null>[]; error?: string }>();
</script>
<template>
  <div class="explain">
    <header>
      <h3>실행 계획</h3>
      <span>EXPLAIN · 추정값</span>
    </header>
    <pre v-if="error" role="status">{{ error }}</pre>
    <div v-else-if="plan" class="plan-scroll">
      <table>
        <thead>
          <tr>
            <th>테이블</th>
            <th>접근 방식</th>
            <th>사용 인덱스</th>
            <th>추정 검사 행</th>
            <th>정렬</th>
            <th>추가 정보</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(row, index) in plan" :key="index">
            <td>{{ row.table ?? "—" }}</td>
            <td>{{ row.type ?? "—" }}</td>
            <td>{{ row.key ?? "없음" }}</td>
            <td>{{ row.rows ?? "—" }}</td>
            <td>
              {{
                row.Extra?.includes("Using filesort") ? "filesort" : "표시 없음"
              }}
            </td>
            <td>{{ row.Extra ?? "—" }}</td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else>실행 계획 미수집</p>
  </div>
</template>
<style scoped>
.explain {
  margin: 16px 0;
  border: 1px solid #ddd;
  border-radius: 6px;
  overflow: hidden;
}
header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 14px;
  background: #fafafa;
}
h3 {
  font-size: 13px;
  margin: 0;
}
header span {
  font-size: 11px;
  color: #777;
}
.plan-scroll {
  overflow: auto;
}
table {
  border-collapse: collapse;
  width: 100%;
  font-size: 12px;
}
th,
td {
  padding: 10px 14px;
  text-align: left;
  white-space: nowrap;
  border-top: 1px solid #e5e5e5;
}
th {
  color: #777;
  font-size: 11px;
  font-weight: 500;
}
pre,
p {
  margin: 0;
  padding: 14px;
  font-size: 12px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
pre {
  color: #b42318;
}
</style>
