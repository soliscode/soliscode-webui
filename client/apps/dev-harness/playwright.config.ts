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
  // One worker: every spec shares the single monolith server AND one owner-scoped workspace document, so
  // parallel spec files race on persisted filter/search/expand state (a normalize in one clobbers another).
  // Serial execution is the correct model for this shared-server harness.
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  reporter: 'list',
  use: { baseURL: 'http://localhost:4173', trace: 'on-first-retry' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: [
    {
      // The shipped default is fail-closed auth (doc 09); the dev profile enables accept-all so the
      // harness has an authenticated session without an IdP (application-dev.yaml).
      command: `java -jar ${MONOLITH_JAR} --spring.profiles.active=dev`,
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
