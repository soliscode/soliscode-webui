import { defineConfig } from 'vitest/config';

// Pure layout/flash logic (grid) and field-contract rules are unit-tested; the React CommandForm
// (rendering + lifecycle) runs under jsdom. The full order-entry flow is a dev-harness Playwright e2e.
export default defineConfig({
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/vitest.setup.ts'],
    // The antd React components (CommandForm, toast notifier, notification panel) render through antd's
    // portal/message machinery under jsdom — a heavy import + async render. Under the full parallel
    // coverage run its tail latency exceeds the 5s default and flakes `findBy*`; 20s matches the layout
    // and app-shell configs (same antd-under-jsdom heaviness).
    testTimeout: 20_000,
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/vitest.setup.ts'],
    },
  },
});
