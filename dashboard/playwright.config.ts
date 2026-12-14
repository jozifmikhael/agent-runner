import { defineConfig } from '@playwright/test';

const DASHBOARD_URL = 'http://127.0.0.1:4173';
const DASHBOARD_START_TIMEOUT_MS = 60_000;
const EXPECT_TIMEOUT_MS = 5000;

// Playwright never starts the control plane: CI runs the jar, locally use `./gradlew bootRun`
// or `bootTestRun` in control-plane/. The preview server proxies /api to CONTROL_PLANE_URL (control-plane-url.ts).
export default defineConfig({
  testDir: 'e2e',
  testMatch: '**/*.e2e.ts',
  globalSetup: './e2e/global-setup.ts',
  // The scenarios share one queue, so they run one after another.
  workers: 1,
  fullyParallel: false,
  retries: 0,
  reporter: [['list'], ['html', { open: 'never' }]],
  expect: { timeout: EXPECT_TIMEOUT_MS },
  use: {
    baseURL: DASHBOARD_URL,
    trace: 'retain-on-failure',
  },
  projects: [{ name: 'chromium', use: { browserName: 'chromium' } }],
  webServer: {
    command: 'npm run preview -- --host 127.0.0.1 --port 4173 --strictPort',
    url: DASHBOARD_URL,
    reuseExistingServer: !process.env.CI,
    env: { AGENT_RUNNER_CLIENT_KEY: '' },
    timeout: DASHBOARD_START_TIMEOUT_MS,
  },
});
