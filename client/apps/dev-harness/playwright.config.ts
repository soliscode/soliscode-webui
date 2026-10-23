import { defineConfig, devices } from '@playwright/test';
const SWP_PORT = process.env.SC_E2E_SWP_PORT ?? '8080';
const SWP_URL = `ws://localhost:${SWP_PORT}/swp`;

// Builds AND starts the monolith; see the script for why the build is not a documented manual step
// (#164: `mvn -pl … package` bundles siblings from ~/.m2, so the jar can be silently stale).
const MONOLITH = '../../../tools/e2e-monolith.sh';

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
      command: `${MONOLITH} dev`,
      url: `http://localhost:${SWP_PORT}/`,
      // NEVER reuse. The build above only runs when Playwright starts the server, so reusing one it
      // did not start hands the suite back exactly the stale jar this config exists to rule out —
      // a guarantee with a hole in it reads, from the failure, like no guarantee at all. A leftover
      // server is now a fast failure ("port already used"), which is the demo suites' rule too.
      reuseExistingServer: false,
      // Headroom for the reactor build the script runs before the JVM even starts.
      timeout: 300_000, // also builds the probe panel pack (#275)
    },
    {
      // BUILD, then preview. `vite preview` serves `dist/` with no build step of its own, so without
      // this the suite tests whatever bundle was last written — the client half of the staleness #164
      // closed on the server side, and the one that made #142 look like missing chrome. The root build
      // (not this app's) because a change in `@soliscode/app-shell` is the usual case; Turbo makes an
      // unchanged workspace a cache hit in seconds.
      command: 'pnpm -w run build && pnpm preview',
      // Only when the port was actually MOVED. Passing it unconditionally would mean every suite
      // builds the CONFIGURED path, leaving the shipped default -- derive ws/wss and host from
      // `location` at runtime -- with no e2e coverage at all; and it splits the turbo cache, so an
      // e2e run and a plain `pnpm build` stop sharing an entry.
      ...(process.env.SC_E2E_SWP_PORT !== undefined ? { env: { VITE_SWP_URL: SWP_URL } } : {}),
      url: 'http://localhost:4173/',
      // Same rule for the same reason, plus one older trap: `vite preview` reads its config once at
      // startup, so a reused preview also serves the CSP header of whatever policy was current when
      // it booted — and turns `csp.spec.ts` green against a policy you have just broken.
      reuseExistingServer: false,
      timeout: 180_000, // the build shares this budget with the preview server
    },
  ],
});
