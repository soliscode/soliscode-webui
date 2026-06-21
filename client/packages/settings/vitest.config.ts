import { defineConfig } from 'vitest/config';

// The registry + cascade + accessor are pure; the useSetting hook + the settings form (React/AntD)
// run under jsdom. Coverage reported, not gated.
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
