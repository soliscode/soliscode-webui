import { defineConfig } from 'vitest/config';

// Pure helpers + the declaration parser, pinned by metadata/vectors/packs (shared with Java).
export default defineConfig({
  test: {
    coverage: {
      provider: 'v8',
      include: ['src/**'],
    },
  },
});
