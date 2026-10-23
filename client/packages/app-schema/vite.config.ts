import { defineConfig } from 'vite';

// Lib mode (doc 12). The generator only: the schema itself is written by scripts/build-schema.mjs.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts', catalog: 'src/catalog.ts' }, formats: ['es'] },
    rolldownOptions: { external: ['@soliscode/panel-sdk', '@soliscode/settings', /^node:/] },
    sourcemap: true,
  },
});
