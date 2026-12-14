<script setup lang="ts">
import { useRoute, useRouter } from "vue-router";
import {
  DataAnalysis,
  Files,
  Monitor,
  Operation,
  Platform,
  SetUp,
  Warning,
} from "@element-plus/icons-vue";

const router = useRouter();
const route = useRoute();
const isActive = (path: string) => route.path === path || route.path.startsWith(path + "/") || route.meta.navigation === path;
const appName = import.meta.env.VITE_APP_NAME || "DB FleetOps";

const menus = [
  { path: "/dashboard", icon: DataAnalysis },
  { path: "/databases", icon: Platform },
  { path: "/clusters", icon: Platform },
  { path: "/jobs", icon: Operation },
  { path: "/verifications", title: "검증", icon: Files, children: [
    { path: "/verifications/recovery", title: "복구 검증" },
    { path: "/verifications/backup", title: "백업 검증" },
  ] },
  { path: "/agents", icon: Monitor },
  { path: "/configuration-profiles", icon: SetUp },
  { path: "/configuration-drifts", icon: Warning },
];
</script>

<template>
  <aside class="sidebar">
    <RouterLink to="/dashboard" class="brand">
      <img class="brand-mark" src="/fleetops-mark.png" alt="" width="30" height="30" />
      <span v-if="appName === 'DB FleetOps'" class="brand-wordmark"><span class="brand-db">DB</span> FleetOps</span>
      <span v-else class="brand-wordmark">{{ appName }}</span>
    </RouterLink>

    <nav class="sidebar-nav" aria-label="운영 메뉴">
      <template v-for="menu in menus" :key="menu.path">
        <section v-if="menu.children" class="nav-group" aria-label="검증">
          <div class="nav-item nav-group-title"><el-icon class="nav-icon" aria-hidden="true"><component :is="menu.icon" /></el-icon>{{ menu.title }}</div>
          <RouterLink v-for="child in menu.children" :key="child.path" :to="child.path"
            :class="['nav-item nav-child', { active: isActive(child.path) }]"
            :aria-current="isActive(child.path) ? 'page' : undefined">{{ child.title }}</RouterLink>
        </section>
        <RouterLink v-else :to="menu.path" :class="['nav-item', { active: isActive(menu.path) }]"
          :aria-current="isActive(menu.path) ? 'page' : undefined">
          <el-icon class="nav-icon" aria-hidden="true"><component :is="menu.icon" /></el-icon>
          {{ router.resolve(menu.path).meta.title }}
        </RouterLink>
      </template>
    </nav>
  </aside>
</template>

<style scoped>
.nav-group-title { color: var(--text); }
.nav-group-title:hover { background: transparent; }
.nav-child { margin-left: 26px; font-size: 13px; }
@media (max-width: 900px) {
  .nav-group { display: flex; align-items: center; gap: 4px; }
  .nav-child { margin-left: 0; }
}
</style>
