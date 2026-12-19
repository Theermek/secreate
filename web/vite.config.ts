import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

// Порты совпадают с compose.yaml и меняются теми же переменными.
const app = `http://127.0.0.1:${process.env.APP_PORT ?? 8100}`;

export default defineConfig({
  plugins: [react()],
  server: {
    port: Number(process.env.WEB_PORT ?? 8102),
    strictPort: true,
    proxy: {
      '/api/health': { target: app, rewrite: () => '/actuator/health' },
      '/api': app,
    },
  },
});
