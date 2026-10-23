import { defineConfig } from 'vite';

// Lib mode (doc 12). Every SHARED module (ADR-0045 D4/D10: React, react-dom, antd, ECharts, the panel
// contract) stays external, so the shell provides the one copy; the depcruise rule allows a pack exactly
// these imports. The module's id/version are written in src/index.ts, pinned equal to pack.json by
// pack.test.ts.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
    rolldownOptions: {
      external: [/^echarts(\/.*)?$/, /^react(-dom)?(\/.*)?$/, 'antd', '@soliscode/panel-sdk'],
    },
  },
});
