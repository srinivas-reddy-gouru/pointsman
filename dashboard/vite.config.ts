/// <reference types="vitest/config" />
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'
import path from 'path'
import { mockApi } from './mock/plugin'

// https://vite.dev/config/
// `npm run dev:mock` serves the control plane from ./mock/fixtures instead of proxying to a
// gateway - see mock/plugin.ts. Dev only: the plugin is apply:'serve'.
const MOCK = process.env.VITE_MOCK === '1'

export default defineConfig({
  plugins: [react(), tailwindcss(), ...(MOCK ? [mockApi()] : [])],
  resolve: {
    alias: {
      '@': path.resolve(__dirname, './src'),
    },
  },
  server: {
    proxy: MOCK ? undefined : {
      // Control-plane API → the Spring gateway. NO rewrite: the browser sees
      // one origin, so the SameSite=Strict session cookie flows. Production
      // mirrors this with nginx proxying /admin/** → gateway:8080.
      //
      // The `bypass` is load-bearing: the SPA's own routes live under /admin-area/**
      // (the hierarchy drill), which a bare '/admin' prefix would shadow — a full-page
      // load / refresh / deep-link of /admin-area/… would be proxied to the gateway
      // (401) instead of served by the SPA. bypass returns index.html for those so
      // React Router owns them, while every real API call (/admin/<segment>) still
      // proxies. (A regex key '^/admin/' also excludes /admin-area, but vite's regex
      // proxy does not forward the POST body — it breaks login; the string key + bypass
      // is the POST-safe form.)
      '/admin': {
        target: 'http://localhost:8080',
        changeOrigin: true,
        bypass: (req) =>
          req.url && (req.url === '/admin-area' || req.url.startsWith('/admin-area/'))
            ? '/index.html'
            : undefined,
      },
      // Data plane (the "send first request" payoff, P3): the Bearer-key /v1
      // call must be same-origin so it's a plain fetch, not cross-origin CORS.
      // Prod mirror: nginx forwards /v1/** → gateway:8080.
      '/v1': {
        target: 'http://localhost:8080',
        changeOrigin: true,
      },
    },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
  },
})
