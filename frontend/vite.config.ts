import react from '@vitejs/plugin-react'
import { defineConfig } from 'vite'

// Dev server proxy: the browser only talks to localhost:5173, so there is no CORS.
// Once an API gateway exists, all of these collapse into a single '/api' -> gateway rule.
export default defineConfig({
  plugins: [react()],
  server: {
    proxy: {
      '/api/events': 'http://localhost:8082',
      '/api/users': 'http://localhost:8081',
      '/api/auth': 'http://localhost:8081',
      '/health/user': {
        target: 'http://localhost:8081',
        rewrite: () => '/actuator/health',
      },
      '/health/event': {
        target: 'http://localhost:8082',
        rewrite: () => '/actuator/health',
      },
    },
  },
})
