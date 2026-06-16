import { defineConfig } from 'vitest/config';

// The pure interpreter and column resolution are unit-tested here; the React shell (menus, catalog,
// opening a view) is exercised under jsdom, and the full table view end-to-end (real server stream →
// SolisGrid) by Playwright in the dev-harness. Coverage reported, not gated.
export default defineConfig({
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/vitest.setup.ts'],
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/vitest.setup.ts'],
    },
  },
});
