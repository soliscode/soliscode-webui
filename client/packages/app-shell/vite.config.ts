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
        '@soliscode/theme',
      ],
    },
  },
});
