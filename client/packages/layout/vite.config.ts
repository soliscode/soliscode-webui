import { defineConfig } from 'vite';

// Lib mode (doc 12): a single entry. React, its JSX runtime, and Dockview stay external — the host
// app provides React/react-dom (peer deps) and bundles Dockview once for the whole window.
export default defineConfig({
  build: {
    lib: { entry: { index: 'src/index.ts' }, formats: ['es'] },
    sourcemap: true,
    rolldownOptions: { external: ['react', 'react-dom', 'react/jsx-runtime', 'dockview'] },
  },
});
