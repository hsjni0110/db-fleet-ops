<script setup lang="ts">
import { useRoute } from 'vue-router';
import RecoveryPage from './RecoveryPage.vue';
const route = useRoute();
</script>
<template>
  <RecoveryPage :key="`${route.params.databaseId}:${route.params.runId}`" verification-only />
</template>
