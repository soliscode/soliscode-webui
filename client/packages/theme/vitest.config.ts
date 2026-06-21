import { defineConfig } from 'vitest/config';

// Theme resolution + derivation are pure and fully unit-tested; per-window :root application
// (ThemeEngine.applyTo) is exercised under jsdom when it lands, and in the dev-harness Playwright
// e2e. Coverage reported, not gated (Q2 gates arrive with the milestone wiring).
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
