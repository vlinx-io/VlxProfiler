import { defineConfig, loadEnv } from 'vite'
import react from '@vitejs/plugin-react'

// Port 19872 matches the port documented in README.md; host is pinned to 127.0.0.1 for IPv4-only
// listening to avoid dual-stack issues where curl succeeds but browsers fail to connect.
export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', 'VLX_')
  const backend = env.VLX_BACKEND_URL || 'http://127.0.0.1:19870'
  const websocket = backend.replace(/^http:/, 'ws:').replace(/^https:/, 'wss:')
  return {
    plugins: [react()],
    server: {
      host: '127.0.0.1',
      port: 19872,
      strictPort: true,
      proxy: {
        // The backend listens on loopback only; proxy in dev mode to avoid CORS configuration
        '/api': { target: backend, changeOrigin: false },
        '/ws': { target: websocket, ws: true },
      },
    },
    preview: {
      host: '127.0.0.1',
      port: 19872,
      strictPort: true,
    },
    build: {
      outDir: 'dist',
      sourcemap: false,
      chunkSizeWarningLimit: 1200,
    },
  }
})
