import { defineConfig } from 'vite';

// Lib mode (doc 12). React, its JSX runtime, Dockview, and the sibling @soliscode packages stay
// external — the host app provides React/react-dom (peer deps) and bundles each dependency once.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
    rolldownOptions: {
      external: [
        'react',
        /^react-dom(\/.*)?$/, // subpaths too: `react-dom/client` (chart-view.tsx) is NOT matched by the bare id
        'react/jsx-runtime',
        'antd',
        'dockview',
        '@soliscode/components',
        '@soliscode/connection',
        '@soliscode/data',
        '@soliscode/layout',
        // One copy of the panel contract and of the settings it re-exports, shared with every pack (ADR-0045 D10).
        '@soliscode/panel-sdk',
        // The finance pack's MODULE stays a separate import, so the app's bundler splits it into the lazy
        // chunk only a document naming finance.* loads. Its pack.json is not listed: the declaration is
        // inlined, so this shell's declaration and its pack module always come from one install.
        '@soliscode/pack-finance',
        /^echarts(\/.*)?$/,
        '@soliscode/settings',
        '@soliscode/theme',
      ],
    },
  },
});
