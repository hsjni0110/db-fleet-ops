<script setup lang="ts">
import { useRouter } from "vue-router";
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
const appName = import.meta.env.VITE_APP_NAME || "DB FleetOps";

const menus = [
  { path: "/dashboard", icon: DataAnalysis },
  { path: "/databases", icon: Platform },
  { path: "/jobs", icon: Operation },
  { path: "/restore-verifications", icon: Files },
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
      <RouterLink
        v-for="menu in menus"
        :key="menu.path"
        :to="menu.path"
        class="nav-item"
        active-class="active"
      >
        <el-icon class="nav-icon" aria-hidden="true">
          <component :is="menu.icon" />
        </el-icon>
        {{ router.resolve(menu.path).meta.title }}
      </RouterLink>
    </nav>
  </aside>
</template>
