import { defineConfig } from 'vite';

// Lib mode (doc 12): a single entry; the data layer stays external.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
    rollupOptions: { external: ['@soliscode/connection'] },
  },
});
