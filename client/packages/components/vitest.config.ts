import { defineConfig } from 'vitest/config';

// Pure layout/flash logic (grid) and field-contract rules are unit-tested; the React CommandForm
// (rendering + lifecycle) runs under jsdom. The full order-entry flow is a dev-harness Playwright e2e.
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
