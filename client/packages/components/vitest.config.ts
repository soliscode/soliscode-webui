import { defineConfig } from 'vitest/config';

// Pure layout/flash logic is unit-tested here; the DOM grid (rendering, pooling, scroll,
// live flashes) is exercised by the dev-harness Playwright e2e. Coverage reported, not gated.
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
