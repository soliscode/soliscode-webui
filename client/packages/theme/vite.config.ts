import { defineConfig } from 'vite';

// Lib mode (doc 12). @soliscode/theme is dependency-free (graph: theme = —). `asset-ref` is the ADR-0026
// asset-ref rule, a subpath of this leaf so every consumer can import it (ADR-0054 D2).
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts', 'asset-ref': 'src/asset-ref.ts' },
      formats: ['es'],
    },
    sourcemap: true,
  },
});
