import { defineConfig } from 'vitest/config';

// The pure controller logic and the React chrome are unit-tested here under jsdom; the live Dockview
// dock tree (real layout measurement, drag/dock, vanilla-content mounting) is exercised by Playwright
// e2e once the host wires it up. Coverage reported, not gated.
export default defineConfig({
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/vitest.setup.ts'],
    // jsdom + the real Dockview React tree is heavy; under full-suite parallelism a render can exceed
    // the 5s default purely from CPU contention (each test runs ~0.7s in isolation). Give headroom.
    testTimeout: 20_000,
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/vitest.setup.ts'],
    },
  },
});
