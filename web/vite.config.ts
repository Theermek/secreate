import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv } from 'vite';

export default defineConfig(({ mode }) => {
  // Порты совпадают с compose.yaml и берутся из тех же переменных или .env в корне.
  const env = loadEnv(mode, '..', '');
  const app = `http://127.0.0.1:${env.APP_PORT ?? 8100}`;

  return {
    plugins: [react()],
    server: {
      port: Number(env.WEB_PORT ?? 8102),
      strictPort: true,
      proxy: {
        '/api/health': { target: app, rewrite: () => '/actuator/health' },
        '/api': app,
      },
    },
  };
});
