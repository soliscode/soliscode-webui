// The /packs route in dev and e2e (ADR-0045 D10, #275). One definition, used by every app's Vite config.
//
// The shell loads its panel pack index and operator pack bundles SAME-ORIGIN (`/packs/...`), so CSP stays
// `script-src 'self'` with no exception. In production a reverse proxy routes /packs to the UI server
// (doc 11). The Vite dev and preview servers are the shell's origin here, so they proxy it instead,
// to the UI server on SC_E2E_SWP_PORT (#219) or 8080. Without this, every window boot would read
// Vite's HTML fallback as the index and report it unavailable.

/**
 * @param {Record<string,string|undefined>} env Vite's `loadEnv(mode, cwd, '')` result
 * @returns {Record<string, string>} a Vite `server.proxy` / `preview.proxy` map
 */
export function packsProxy(env) {
  const port = env.SC_E2E_SWP_PORT ?? process.env.SC_E2E_SWP_PORT ?? '8080';
  return { '/packs': `http://localhost:${port}` };
}
