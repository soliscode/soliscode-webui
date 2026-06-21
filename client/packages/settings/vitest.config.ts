import { defineConfig } from 'vitest/config';

// The registry + cascade + accessor are pure and fully unit-tested. Coverage reported, not gated.
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
