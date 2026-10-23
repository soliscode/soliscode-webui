import { defineConfig, loadEnv } from 'vite';
// The client CSP (ADR-0025, #140). Same builder as the demo app — see the note there.
import { cspPlugin } from '../../../tools/csp/vite.mjs';
// The /packs route (ADR-0045 D10): same-origin to the UI server, as the production proxy routes it.
import { packsProxy } from '../../../tools/packs/vite.mjs';

// Two pages: the original vanilla walking skeleton (index.html) and the React app shell (shell.html).
export default defineConfig(({ mode }) => {
  // `loadEnv`, not `process.env` — the app reads OIDC config via `import.meta.env`, which includes
  // `.env` files. See the demo's config for why that distinction is load-bearing.
  const env = loadEnv(mode, process.cwd(), '');

  return {
    build: {
      sourcemap: true,
      rolldownOptions: { input: { index: 'index.html', shell: 'shell.html' } },
    },
    worker: { format: 'es' },
    server: { proxy: packsProxy(env) },
    preview: { proxy: packsProxy(env) },
    // Per REQUEST, not static headers: the SWP origin follows the page's own host, so a
    // baked-in `localhost` would block the socket for anyone using `vite --host`, `127.0.0.1`, or
    // a LAN address. Covers dev and preview from one plugin, so they cannot drift apart.
    plugins: [cspPlugin({ env })],
  };
});
