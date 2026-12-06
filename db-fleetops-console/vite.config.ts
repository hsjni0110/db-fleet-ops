import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// https://vite.dev/config/
export default defineConfig({
  plugins: [vue()],
  server: {
    proxy: process.env.DB_FLEETOPS_DEV_API_TARGET
      ? { "/api": process.env.DB_FLEETOPS_DEV_API_TARGET }
      : undefined,
  },
})
