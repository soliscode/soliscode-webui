import { defineConfig, devices } from '@playwright/test';

// Builds AND starts the monolith (#164) — see tools/e2e-monolith.sh.
const MONOLITH = '../../../tools/e2e-monolith.sh';
// The gateway port, so a suite can follow a monolith moved off 8080 (#219). VITE_SWP_URL goes to the
// client BUILD below, not to preview: Vite substitutes import.meta.env at bundle time.
const SWP_PORT = process.env.SC_E2E_SWP_PORT ?? '8080';
const SWP_URL = `ws://localhost:${SWP_PORT}/swp`;

// The demo-system suite (demo-system-app.md): starts the monolith under the `demo-system` profile
// (SWP server on :8080 serving demo-system.json — the OSHI host-info app; --enable-native-access
// for JNA, ADR-0024) and the same demo preview (:4174 — one shell binary, the served metadata
// differs), then asserts the processes panel. Shares ports with playwright.config.ts, so the two
// suites run sequentially; `reuseExistingServer: false` on BOTH servers (#164) makes a leftover one a
// fast failure instead of silently testing the wrong app — or the right app from a stale build.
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
      command: `${MONOLITH} dev,demo-system --enable-native-access=ALL-UNNAMED`,
      url: `http://localhost:${SWP_PORT}/`,
      reuseExistingServer: false,
      // The script builds the jar first; the OSHI app then skips the 10k-instrument simulator.
      timeout: 240_000,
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
      url: 'http://localhost:4174/',
      // Never reused, like the monolith beside it: the build above runs only when Playwright starts
      // the preview, and a reused one serves whatever `dist/` and CSP header it booted with.
      reuseExistingServer: false,
      timeout: 180_000, // the build shares this budget with the preview server
    },
  ],
});
