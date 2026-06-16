import { defineConfig } from 'vite';

// Two pages: the original vanilla walking skeleton (index.html) and the React app shell (shell.html).
export default defineConfig({
  build: {
    sourcemap: true,
    rollupOptions: { input: { index: 'index.html', shell: 'shell.html' } },
  },
  worker: { format: 'es' },
});
