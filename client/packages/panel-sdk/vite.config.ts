import { defineConfig } from 'vite';

// Lib mode (doc 12): the contract entry and the test-only kit (`./testing`, #276). The contract is types
// plus small pure helpers: React is a type-only peer and the sibling packages stay external so a pack and
// the shell share one copy (ADR-0045 D10). The kit imports react-dom lazily, and only when a pack renders.
export default defineConfig({
  build: {
    lib: {
      entry: { index: 'src/index.ts', testing: 'src/testing/index.ts' },
      formats: ['es'],
    },
    rolldownOptions: {
      external: [
        'react',
        'react-dom',
        'react-dom/client',
        '@soliscode/connection',
        '@soliscode/settings',
        '@soliscode/settings/values',
        '@soliscode/theme',
        '@soliscode/theme/asset-ref',
      ],
    },
    sourcemap: true,
  },
});
