import tailwindcss from '@tailwindcss/vite'
import react from '@vitejs/plugin-react'
import { defineConfig } from 'vitest/config'

// Where the backend listens. The browser never sees this address: it sends its requests to Vite,
// which forwards everything under /api. Both therefore have one origin, and no CORS is needed.
const backendUrl = process.env.BACKEND_URL ?? 'http://127.0.0.1:8080'
const proxy = { '/api': backendUrl }

export default defineConfig({
  plugins: [react(), tailwindcss()],
  server: { host: '127.0.0.1', port: 5173, strictPort: true, proxy },
  preview: { host: '127.0.0.1', port: 4173, strictPort: true, proxy },
  test: {
    environment: 'jsdom',
    setupFiles: './vitest.setup.ts',
  },
})
