import { panelPackTest } from '@soliscode/panel-sdk/vite';
import { mergeConfig } from 'vite';
import { defineConfig } from 'vitest/config';

// The kit's config (#276): its createRoot spy and the DOM stubs ECharts' canvas renderer needs, so the
// kit runs the SHIPPED module, not a test-only SVG mount.
export default mergeConfig(
  panelPackTest(),
  defineConfig({
    test: {
      // One process per test file (vitest 4's default, made explicit): the time-and-sales test sets
      // process.env.TZ at run time, which Node applies to Date only in a real process, not a worker
      // thread (measured: forks and vmForks honour it; threads and vmThreads do not).
      pool: 'forks',
      coverage: {
        provider: 'v8',
        include: ['src/**'],
        exclude: ['src/canvas-colour-fake.ts'],
      },
    },
  })
);
