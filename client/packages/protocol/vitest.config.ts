import { defineConfig } from 'vitest/config';

// Q2 (doc 03): client critical paths ≥ 90% branch — protocol is named critical path.
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
      exclude: ['src/gen/**'],
      thresholds: {
        lines: 80,
        statements: 80,
        functions: 80,
        branches: 90,
      },
    },
  },
});
