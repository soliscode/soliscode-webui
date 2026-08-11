import { defineConfig, devices } from '@playwright/test';

const MONOLITH_JAR =
  '../../../server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar';

// Starts the monolith under the `demo` profile (SWP server on :8080, serving demo.json — the Market
// app) and the demo preview (:4174), then runs the browser tests. `dev` enables accept-all auth so the
// shell boots without an IdP; `demo` swaps the bundled Application Definition to the Market app.
export default defineConfig({
  testDir: './e2e',
  timeout: 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  // One worker: every spec shares the single monolith server AND one owner-scoped workspace document, and
  // the blotter book is shared monolith state — serial execution is the correct model for this harness.
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  reporter: 'list',
  use: { baseURL: 'http://localhost:4174', trace: 'on-first-retry' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: [
    {
      command: `java -jar ${MONOLITH_JAR} --spring.profiles.active=dev,demo`,
      url: 'http://localhost:8080/',
      // Never reuse :8080 — a leftover monolith from the demo-system suite (or any other profile)
      // must be a fast failure, not a silent run against the wrong app (demo-system-app.md).
      reuseExistingServer: false,
      // The monolith boots a 10k-instrument simulator + full Spring context; allow generous headroom.
      timeout: 180_000,
    },
    {
      command: 'pnpm preview',
      url: 'http://localhost:4174/',
      reuseExistingServer: !process.env.CI,
      timeout: 60_000,
    },
  ],
});
