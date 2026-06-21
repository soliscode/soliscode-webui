import { defineConfig } from 'vite';

// Two pages: a static landing/intro (index.html) and the metadata-driven app shell (shell.html).
export default defineConfig({
  build: {
    sourcemap: true,
    rollupOptions: { input: { index: 'index.html', shell: 'shell.html' } },
  },
  worker: { format: 'es' },
});
