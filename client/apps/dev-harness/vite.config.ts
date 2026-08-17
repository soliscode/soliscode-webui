import { defineConfig, loadEnv } from 'vite';
// The client CSP (ADR-0025, #140). Same builder as the demo app — see the note there.
import { viteSecurityHeaders } from '../../../tools/csp/vite.mjs';

const PORT = 4173;

// Two pages: the original vanilla walking skeleton (index.html) and the React app shell (shell.html).
export default defineConfig(({ mode }) => {
  // `loadEnv`, not `process.env` — the app reads OIDC config via `import.meta.env`, which includes
  // `.env` files. See the demo's config for why that distinction is load-bearing.
  const env = loadEnv(mode, process.cwd(), '');

  return {
    build: {
      sourcemap: true,
      rollupOptions: { input: { index: 'index.html', shell: 'shell.html' } },
    },
    worker: { format: 'es' },
    server: { headers: viteSecurityHeaders({ mode: 'dev', port: PORT, env }) },
    // What `pnpm e2e` serves, and therefore the policy the e2e suite actually exercises.
    preview: { headers: viteSecurityHeaders({ mode: 'preview', port: PORT, env }) },
  };
});
