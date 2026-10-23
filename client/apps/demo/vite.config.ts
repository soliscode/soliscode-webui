import { defineConfig, loadEnv } from 'vite';
// The client CSP (ADR-0025, #140). One builder, shared with dev-harness — a policy copied per app
// would drift, and the drift would be invisible until it broke in exactly one of them.
import { cspPlugin } from '../../../tools/csp/vite.mjs';
// The /packs route (ADR-0045 D10): same-origin to the UI server, as the production proxy routes it.
import { packsProxy } from '../../../tools/packs/vite.mjs';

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
      rolldownOptions: { input: { index: 'index.html', shell: 'shell.html' } },
    },
    worker: { format: 'es' },
    server: { proxy: packsProxy(env) },
    preview: { proxy: packsProxy(env) },
    // `pnpm demo` runs DEV, not preview (tools/run-demo.sh), so dev carries the same policy as the
    // tested one, differing only by the two documented Vite deltas — otherwise the thing people
    // actually look at would be the thing nothing tests.
    // Per REQUEST, not static headers: the SWP origin follows the page's own host, so a
    // baked-in `localhost` would block the socket for anyone using `vite --host`, `127.0.0.1`, or
    // a LAN address. Covers dev and preview from one plugin, so they cannot drift apart.
    plugins: [cspPlugin({ env })],
  };
});
