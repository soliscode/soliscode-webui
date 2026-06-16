import { defineConfig } from 'vite';

// Lib mode (doc 12): a single entry; the pure interpreter has no runtime deps.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
  },
});
