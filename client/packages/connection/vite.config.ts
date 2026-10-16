import { defineConfig } from 'vite';

// Lib mode (doc 12); two entries — the window client (index) and the worker core.
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts', 'worker-core': 'src/worker-core.ts' },
      formats: ['es'],
    },
    sourcemap: true,
    rolldownOptions: {
      external: ['@soliscode/protocol', '@bufbuild/protobuf'],
    },
  },
});
