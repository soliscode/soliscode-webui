import { defineConfig, devices } from '@playwright/test';

// Builds AND starts the monolith (#164) — see tools/e2e-monolith.sh.
const MONOLITH = '../../../tools/e2e-monolith.sh';
// The gateway port, so a suite can follow a monolith moved off 8080 (#219). VITE_SWP_URL goes to the
// client BUILD below, not to preview: Vite substitutes import.meta.env at bundle time.
const SWP_PORT = process.env.SC_E2E_SWP_PORT ?? '8080';
const SWP_URL = `ws://localhost:${SWP_PORT}/swp`;

// The example MARKET app suite (#300/#301, doc 16 G5): the monolith under the plain `dev` profile serving
// examples/market/metadata/market.json (a FILE, `-Dwebui.metadata.bundled=file:…`), with the finance pack
// installed into a scratch `webui.packs.dir` by the e2e script exactly as an operator installs it (the
// script installs packs under `dev`), and the same stock demo shell on :4174 (no app code). Shares ports
// with the other suites, so they run sequentially; `reuseExistingServer: false` on both servers (#164).
export default defineConfig({
  testDir: './e2e-market',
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
      // The script cds to the repo root and passes the extra arguments to the JVM, before `-jar`.
      command: `${MONOLITH} dev -Dwebui.metadata.bundled=file:examples/market/metadata/market.json`,
      url: `http://localhost:${SWP_PORT}/`,
      reuseExistingServer: false,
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
