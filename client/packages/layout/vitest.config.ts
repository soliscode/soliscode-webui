import { defineConfig } from 'vitest/config';

// The pure controller logic and the React chrome are unit-tested here under jsdom; the live Dockview
// dock tree (real layout measurement, drag/dock, vanilla-content mounting) is exercised by Playwright
// e2e once the host wires it up. Coverage reported, not gated.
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
