import { defineConfig } from 'vite';

// Lib mode (doc 12). ECharts and the panel contract are SHARED modules (ADR-0045 D4/D10): the shell
// provides one copy of each, so they stay external. pack.json is inlined into the module, so the
// version the module reports (definePack) is the one the declaration states.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
    rolldownOptions: {
      external: [/^echarts(\/.*)?$/, '@soliscode/panel-sdk'],
    },
  },
});
