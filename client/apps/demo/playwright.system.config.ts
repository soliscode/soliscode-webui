import { defineConfig, devices } from '@playwright/test';

const MONOLITH_JAR =
  '../../../server/webui-monolith-app/target/webui-monolith-app-0.1.0-SNAPSHOT.jar';

// The demo-system suite (demo-system-app.md): starts the monolith under the `demo-system` profile
// (SWP server on :8080 serving demo-system.json — the OSHI host-info app; --enable-native-access
// for JNA, ADR-0024) and the same demo preview (:4174 — one shell binary, the served metadata
// differs), then asserts the processes panel. Shares ports with playwright.config.ts, so the two
// suites run sequentially; `reuseExistingServer: false` on the monolith makes a leftover server
// from the OTHER profile a fast failure instead of silently testing the wrong app.
export default defineConfig({
  testDir: './e2e-system',
  timeout: 60_000,
  expect: { timeout: 15_000 },
  fullyParallel: false,
  // One worker: the specs share the single monolith server and one owner-scoped workspace document.
  workers: 1,
  retries: process.env.CI ? 1 : 0,
  reporter: 'list',
  use: { baseURL: 'http://localhost:4174', trace: 'on-first-retry' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: [
    {
      command: `java --enable-native-access=ALL-UNNAMED -jar ${MONOLITH_JAR} --spring.profiles.active=dev,demo-system`,
      url: 'http://localhost:8080/',
      reuseExistingServer: false,
      // Full Spring context; generous headroom (the OSHI app skips the 10k-instrument simulator).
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
