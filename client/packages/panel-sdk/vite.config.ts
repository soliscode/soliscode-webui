import { defineConfig } from 'vite';

// Lib mode (doc 12); single entry. The contract is types plus small pure helpers: React is a type-only
// peer and the sibling packages stay external so a pack and the shell share one copy (ADR-0045 D10).
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts' },
      formats: ['es'],
    },
    rolldownOptions: {
      external: ['react', '@soliscode/connection', '@soliscode/settings'],
    },
    sourcemap: true,
  },
});
