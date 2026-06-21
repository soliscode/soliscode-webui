import { defineConfig } from 'vite';

// Lib mode (doc 12); single entry. The settings core is dependency-free; the connection-backed
// persistence + the AntD dialog arrive with the milestone wiring slice.
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts' },
      formats: ['es'],
    },
    sourcemap: true,
  },
});
