import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// Dev server proxy: the browser only talks to localhost:5173, so there is no CORS.
// Every API call goes to the API gateway (:8080), which routes it to the right service.
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api': 'http://localhost:8080',
      '/health': 'http://localhost:8080',
    },
  },
})
