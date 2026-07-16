import { defineConfig } from 'vite';

// Lib mode (doc 12); single entry. @soliscode/expr is dependency-free (graph: expr = —).
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts' },
      formats: ['es'],
    },
    sourcemap: true,
  },
});
