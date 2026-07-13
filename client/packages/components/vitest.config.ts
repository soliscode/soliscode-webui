import { defineConfig } from 'vitest/config';

// Pure layout/flash logic (grid) and field-contract rules are unit-tested; the React CommandForm
// (rendering + lifecycle) runs under jsdom. The full order-entry flow is a dev-harness Playwright e2e.
export default defineConfig({
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/vitest.setup.ts'],
    // The antd React components (CommandForm, toast notifier, notification panel) render through antd's
    // portal/message machinery under jsdom — a heavy async render whose tail latency, under the full
    // parallel coverage run (workers oversubscribing the CPUs), exceeds the defaults. Two INDEPENDENT
    // timeouts govern these tests: this `testTimeout` bounds the whole test, while `waitFor`/`findBy*`
    // have their OWN 1s default — the one that was actually flaking (issue #59). The real fix is
    // `configure({ asyncUtilTimeout })` in vitest.setup.ts; this 20s ceiling just gives the slow render
    // room to finish (matches the layout + app-shell configs), and must stay > asyncUtilTimeout.
    testTimeout: 20_000,
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/vitest.setup.ts'],
    },
  },
});
