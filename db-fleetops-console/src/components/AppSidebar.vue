<script setup lang="ts">
import { reactive, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import {
  DataAnalysis,
  Files,
  Monitor,
  Operation,
  Platform,
} from "@element-plus/icons-vue";

const router = useRouter();
const route = useRoute();
const isActive = (path: string) =>
  route.path === path ||
  route.path.startsWith(path + "/") ||
  route.meta.navigation === path;
const appName = import.meta.env.VITE_APP_NAME || "DB FleetOps";

const menus = [
  { path: "/dashboard", icon: DataAnalysis },
  { path: "/databases", icon: Platform },
  {
    path: "/clusters",
    title: "클러스터",
    icon: Platform,
    children: [
      { path: "/clusters/ha", title: "HA 정책" },
      { path: "/clusters/scaling", title: "Auto Scaling" },
      { path: "/clusters/topology", title: "토폴로지" },
      { path: "/clusters/transitions", title: "전환 로그" },
    ],
  },
  { path: "/sql-editor", icon: Files },
  { path: "/workloads", icon: DataAnalysis },
  {
    path: "/analysis",
    title: "분석",
    icon: DataAnalysis,
    children: [{ path: "/analysis/queries", title: "쿼리 분석" }],
  },
  {
    path: "/jobs",
    title: "운영 작업",
    icon: Operation,
    children: [
      { path: "/jobs/request", title: "작업 요청" },
      { path: "/jobs/history", title: "작업 이력" },
    ],
  },
  {
    path: "/verifications",
    title: "검증",
    icon: Files,
    children: [
      { path: "/verifications/recovery", title: "복구 검증" },
      { path: "/verifications/backup", title: "백업 검증" },
      { path: "/verifications/configuration", title: "설정 점검" },
      { path: "/verifications/configuration-profiles", title: "설정 기준" },
    ],
  },
  { path: "/agents", icon: Monitor },
];
const expanded = reactive<Record<string, boolean>>({});
watch(
  () => route.path,
  (path) => {
    for (const menu of menus) {
      if (
        menu.children &&
        (path === menu.path ||
          path.startsWith(menu.path + "/") ||
          menu.children.some((child) => child.path === route.meta.navigation))
      ) {
        expanded[menu.path] = true;
      }
    }
  },
  { immediate: true },
);
function destination(path: string) {
  return path.startsWith("/clusters/") && route.path.startsWith("/clusters/")
    ? { path, query: route.query }
    : { path };
}
</script>

<template>
  <aside class="sidebar">
    <RouterLink to="/dashboard" class="brand">
      <img
        class="brand-mark"
        src="/fleetops-mark.png"
        alt=""
        width="30"
        height="30"
      />
      <span v-if="appName === 'DB FleetOps'" class="brand-wordmark"
        ><span class="brand-db">DB</span> FleetOps</span
      >
      <span v-else class="brand-wordmark">{{ appName }}</span>
    </RouterLink>

    <nav class="sidebar-nav" aria-label="운영 메뉴">
      <template v-for="menu in menus" :key="menu.path">
        <section
          v-if="menu.children"
          class="nav-group"
          :aria-label="menu.title"
        >
          <button
            type="button"
            :class="[
              'nav-item',
              'nav-group-title',
              { 'group-active': isActive(menu.path) },
            ]"
            :aria-expanded="!!expanded[menu.path]"
            :aria-controls="`nav${menu.path.replaceAll('/', '-')}`"
            @click="expanded[menu.path] = !expanded[menu.path]"
          >
            <el-icon class="nav-icon" aria-hidden="true"
              ><component :is="menu.icon"
            /></el-icon>
            <span>{{ menu.title }}</span
            ><span class="chevron" aria-hidden="true">{{
              expanded[menu.path] ? "⌄" : "›"
            }}</span>
          </button>
          <div
            v-show="expanded[menu.path]"
            :id="`nav${menu.path.replaceAll('/', '-')}`"
          >
            <RouterLink
              v-for="child in menu.children"
              :key="child.path"
              :to="destination(child.path)"
              :class="[
                'nav-item',
                'nav-child',
                { active: isActive(child.path) },
              ]"
              :aria-current="isActive(child.path) ? 'page' : undefined"
              >{{ child.title }}</RouterLink
            >
          </div>
        </section>
        <RouterLink
          v-else
          :to="menu.path"
          :class="['nav-item', { active: isActive(menu.path) }]"
          :aria-current="isActive(menu.path) ? 'page' : undefined"
        >
          <el-icon class="nav-icon" aria-hidden="true"
            ><component :is="menu.icon"
          /></el-icon>
          {{ router.resolve(menu.path).meta.title }}
        </RouterLink>
      </template>
    </nav>
  </aside>
</template>

<style scoped>
.nav-group-title {
  width: 100%;
  border: 0;
  background: transparent;
  font: inherit;
  text-align: left;
  cursor: pointer;
  color: var(--text);
}
.nav-group-title.group-active {
  font-weight: 600;
}
.nav-group-title:focus-visible {
  outline: 2px solid currentColor;
  outline-offset: -2px;
}
.chevron {
  margin-left: auto;
  font-size: 18px;
}
.nav-child {
  margin-left: 26px;
  font-size: 13px;
}
@media (max-width: 900px) {
  .nav-child {
    margin-left: 12px;
  }
}
</style>
