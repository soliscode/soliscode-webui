import { defineConfig } from 'vitest/config';

// The CommandTracker is pure TS driven by a scripted fake connection — fully unit-tested here.
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
