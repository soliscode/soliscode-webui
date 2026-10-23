import { mergeConfig } from 'vite';
import { defineConfig } from 'vitest/config';

import { panelPackTest } from './vite.mjs';

// Pure helpers + the declaration parser, pinned by metadata/vectors/packs (shared with Java), and the
// pack kit, which runs under the same config a pack's own tests use (#276).
export default mergeConfig(
  panelPackTest(),
  defineConfig({
    test: {
      coverage: {
        provider: 'v8',
        include: ['src/**'],
      },
    },
  })
);
