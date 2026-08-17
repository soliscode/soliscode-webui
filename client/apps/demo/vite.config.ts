import { defineConfig } from 'vite';
// The client CSP (ADR-0025, #140). One builder, shared with dev-harness — a policy copied per app
// would drift, and the drift would be invisible until it broke in exactly one of them.
import { viteSecurityHeaders } from '../../../tools/csp/vite.mjs';

const PORT = 4174;

// Two pages: a static landing/intro (index.html) and the metadata-driven app shell (shell.html).
export default defineConfig({
  build: {
    sourcemap: true,
    rollupOptions: { input: { index: 'index.html', shell: 'shell.html' } },
  },
  worker: { format: 'es' },
  // `pnpm demo` runs DEV, not preview (tools/run-demo.sh) — so dev carries the same policy as the
  // tested one, differing only by the two documented Vite deltas. If the demo ran a loosely-relaxed
  // policy, the thing people actually look at would be the thing nothing tests.
  server: { headers: viteSecurityHeaders({ mode: 'dev', port: PORT }) },
  preview: { headers: viteSecurityHeaders({ mode: 'preview', port: PORT }) },
});
