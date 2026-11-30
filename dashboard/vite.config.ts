import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';
import { CONTROL_PLANE_URL } from './control-plane-url';

// One definition for both servers: #27 runs the built app under `vite preview`.
// The Host header is left alone (`changeOrigin: false`): the control plane then sees the
// browser's Origin and Host agree, so no CORS origin has to be allowed for the dashboard.
// Vite's string shorthand would rewrite Host and make every POST a rejected cross-origin one.
const apiProxy = {
  '/api': { target: CONTROL_PLANE_URL, changeOrigin: false },
};

export default defineConfig({
  plugins: [react()],
  server: { proxy: apiProxy },
  preview: { proxy: apiProxy },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    setupFiles: ['src/test/setup.ts'],
  },
});
