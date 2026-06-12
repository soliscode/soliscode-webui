import { defineConfig } from 'vite';

// Vite lib mode per doc 12 §Client build; all @soliscode/* packages build ESM.
export default defineConfig({
  build: {
    lib: {
      entry: 'src/index.ts',
      formats: ['es'],
      fileName: 'index',
    },
    sourcemap: true,
  },
});
