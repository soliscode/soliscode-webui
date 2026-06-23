import { defineConfig } from 'vitest/config';

// The pure interpreter and column resolution are unit-tested here; the React shell (menus, catalog,
// opening a view) is exercised under jsdom, and the full table view end-to-end (real server stream →
// SolisGrid) by Playwright in the dev-harness. Coverage reported, not gated.
export default defineConfig({
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/vitest.setup.ts'],
    // The shell renders antd + Dockview + React under jsdom (a very heavy import/environment); under
    // full-suite load a render-heavy test can exceed the 5s default as tail latency, not a real hang.
    testTimeout: 20_000,
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/vitest.setup.ts'],
    },
  },
});
