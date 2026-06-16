import { defineConfig } from 'vitest/config';

// The pure Application Definition interpreter is unit-tested here; the React composition root +
// Dockview layout are exercised by Playwright e2e once they land. Coverage reported, not gated.
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
