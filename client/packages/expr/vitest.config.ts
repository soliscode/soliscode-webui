import { defineConfig } from 'vitest/config';

// The evaluator is pure — fully unit-tested + pinned by the grammar vector suite (vectors/).
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
