import { defineConfig } from 'vite';

// Lib mode (doc 12). React + AntD are peers — externalized, not bundled. `values` is the React-free
// value rule (#277).
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts', values: 'src/values.ts' },
      formats: ['es'],
    },
    sourcemap: true,
    rolldownOptions: {
      external: ['react', 'react-dom', 'react/jsx-runtime', 'antd'],
    },
  },
});
