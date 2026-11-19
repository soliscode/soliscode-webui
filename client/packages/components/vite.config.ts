import { defineConfig } from 'vite';

// Lib mode (doc 12): React, its JSX runtime, antd, echarts (incl. its tree-shaken subpaths), and the
// sibling @soliscode packages stay external — the host app provides them and bundles each once.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
    rolldownOptions: {
      external: [
        'react',
        'react-dom',
        'react/jsx-runtime',
        'antd',
        'dayjs',
        /^echarts(\/.*)?$/,
        '@soliscode/connection',
        '@soliscode/data',
        '@soliscode/expr',
        '@soliscode/theme',
        '@soliscode/theme/asset-ref',
      ],
    },
  },
});
