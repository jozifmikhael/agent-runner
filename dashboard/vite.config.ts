import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// One definition for both servers: #27 runs the built app under `vite preview`.
const apiProxy = { '/api': 'http://127.0.0.1:8080' };

export default defineConfig({
  plugins: [react()],
  server: { proxy: apiProxy },
  preview: { proxy: apiProxy },
  test: {
    environment: 'jsdom',
    setupFiles: ['src/test/setup.ts'],
  },
});
