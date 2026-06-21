import { defineConfig } from 'vite';

// Lib mode (doc 12); single entry. @soliscode/theme is dependency-free (graph: theme = —).
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts' },
      formats: ['es'],
    },
    sourcemap: true,
  },
});
