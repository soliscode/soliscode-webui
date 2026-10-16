import { defineConfig } from 'vite';

// Lib mode (doc 12); single entry. @soliscode/data layers the CommandTracker over the connection
// transport, so @soliscode/connection is an external peer of the bundle (graph: data → connection).
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts' },
      formats: ['es'],
    },
    sourcemap: true,
    rolldownOptions: {
      external: ['@soliscode/connection'],
    },
  },
});
