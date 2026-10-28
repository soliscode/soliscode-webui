import { panelPackTest } from '@soliscode/panel-sdk/vite';
import { mergeConfig } from 'vite';
import { defineConfig } from 'vitest/config';

// The kit's config (#276): its createRoot spy and the DOM stubs ECharts' canvas renderer needs, so the
// kit runs the SHIPPED module, not a test-only SVG mount.
export default mergeConfig(
  panelPackTest(),
  defineConfig({
    test: {
      coverage: {
        provider: 'v8',
        include: ['src/**'],
        exclude: ['src/canvas-colour-fake.ts'],
      },
    },
  })
);
