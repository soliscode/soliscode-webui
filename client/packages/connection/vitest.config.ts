import { defineConfig } from 'vitest/config';

// M0 skeleton: coverage reported, not gated (the window client is unit-tested here; the
// worker core + real WebSocket handshake are exercised by the dev-harness Playwright e2e).
// Q2 coverage gates arrive with the full connection layer in M1.
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/**/*.bench.ts'], // benchmarks run via `pnpm bench`, not the coverage gate
    },
  },
});
