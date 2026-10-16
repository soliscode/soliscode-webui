import { defineConfig } from 'vite';

// Lib mode (doc 12); single entry. React + AntD are peers — externalized, not bundled.
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts' },
      formats: ['es'],
    },
    sourcemap: true,
    rolldownOptions: {
      external: ['react', 'react-dom', 'react/jsx-runtime', 'antd'],
    },
  },
});
