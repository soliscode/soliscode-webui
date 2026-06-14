import { defineConfig, devices } from '@playwright/test';

const MONOLITH_JAR =
  '../../../server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar';

// Starts the monolith (SWP server on :8080) and the dev-harness preview (:4173), then runs the
// browser tests. The monolith serves a static readiness page at "/" for the web-server probe.
export default defineConfig({
  testDir: './e2e',
  timeout: 30_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  retries: process.env.CI ? 1 : 0,
  reporter: 'list',
  use: { baseURL: 'http://localhost:4173', trace: 'on-first-retry' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: [
    {
      command: `java -jar ${MONOLITH_JAR}`,
      url: 'http://localhost:8080/',
      reuseExistingServer: !process.env.CI,
      timeout: 90_000,
    },
    {
      command: 'pnpm preview',
      url: 'http://localhost:4173/',
      reuseExistingServer: !process.env.CI,
      timeout: 60_000,
    },
  ],
});
