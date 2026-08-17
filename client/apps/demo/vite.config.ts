import { defineConfig, loadEnv } from 'vite';
// The client CSP (ADR-0025, #140). One builder, shared with dev-harness — a policy copied per app
// would drift, and the drift would be invisible until it broke in exactly one of them.
import { viteSecurityHeaders } from '../../../tools/csp/vite.mjs';

const PORT = 4174;

// Two pages: a static landing/intro (index.html) and the metadata-driven app shell (shell.html).
export default defineConfig(({ mode }) => {
  // `loadEnv`, NOT `process.env`. The app reads its OIDC endpoints through `import.meta.env`
  // (src/oidc-env.ts), which Vite populates from `.env` files as well as the shell environment —
  // and `.env` files are the normal way to configure this. Reading `process.env` here would build a
  // policy whose `connect-src` omits the IdP origin precisely when OIDC is configured that way, so
  // login would work in dev (no OIDC) and the token exchange would be blocked in production.
  // The empty prefix loads every key, not just `VITE_*`, so `SWP_WS_ORIGINS` resolves too.
  const env = loadEnv(mode, process.cwd(), '');

  return {
    build: {
      sourcemap: true,
      rollupOptions: { input: { index: 'index.html', shell: 'shell.html' } },
    },
    worker: { format: 'es' },
    // `pnpm demo` runs DEV, not preview (tools/run-demo.sh) — so dev carries the same policy as the
    // tested one, differing only by the two documented Vite deltas. If the demo ran a
    // loosely-relaxed policy, the thing people actually look at would be the thing nothing tests.
    server: { headers: viteSecurityHeaders({ mode: 'dev', port: PORT, env }) },
    preview: { headers: viteSecurityHeaders({ mode: 'preview', port: PORT, env }) },
  };
});
