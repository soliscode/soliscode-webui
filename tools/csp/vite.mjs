// Vite glue for the client CSP (ADR-0025, #140).
//
// Both apps call `viteSecurityHeaders()` so the policy is derived in ONE place. Keeping this out of
// csp.mjs keeps the policy builder pure and env-free (and therefore trivially testable); everything
// here is the "where do the origins come from" half.
import { securityHeaders } from './csp.mjs';

/** Local hosts a developer might actually type. Both spellings are distinct CSP origins. */
const LOCAL_HOSTS = ['localhost', '127.0.0.1'];

/** The SWP endpoint's port (doc 11 / the monolith's default). */
const SWP_PORT = 8080;

/**
 * SWP websocket origins.
 *
 * The client builds its socket URL from `location.hostname` at runtime, so the CSP has to name
 * whatever host the page is served from. Locally that is `localhost` or `127.0.0.1` — different
 * origins to CSP even though they are the same machine — and both `ws:`/`wss:` since the demo
 * derives the scheme from the page protocol. Anything else (a LAN IP, a real deployment) is
 * explicit via `SWP_WS_ORIGINS`, comma-separated.
 */
function wsOriginsFrom(env) {
  const configured = env.SWP_WS_ORIGINS ?? env.VITE_SWP_WS_ORIGINS;
  if (configured) {
    return configured
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
  }
  return LOCAL_HOSTS.flatMap((host) => [`ws://${host}:${SWP_PORT}`, `wss://${host}:${SWP_PORT}`]);
}

/**
 * OIDC origins the worker may fetch.
 *
 * Derived from the SAME `VITE_OIDC_*` env the app itself reads (each app's `src/oidc-env.ts`), so the
 * policy cannot disagree with the client's actual configuration. All three endpoints are included
 * rather than just the token endpoint: a provider may split token/authorize/logout across hosts,
 * and the cost of naming an origin the app merely navigates to is nil next to the cost of a
 * discovery or refresh call being blocked in production. Absent config (the default local
 * experience) yields none.
 */
function idpOriginsFrom(env) {
  return [
    env.VITE_OIDC_TOKEN_ENDPOINT,
    env.VITE_OIDC_AUTH_ENDPOINT,
    env.VITE_OIDC_END_SESSION_ENDPOINT,
    env.VITE_OIDC_DISCOVERY_URL,
  ].filter((v) => typeof v === 'string' && v.length > 0);
}

/**
 * Headers for a Vite `server` (dev) or `preview` block.
 *
 * @param {object} opts
 * @param {'dev'|'preview'} opts.mode
 * @param {number} opts.port the app's own port — dev's HMR websocket rides it
 * @param {Record<string,string|undefined>} [opts.env] Vite's `loadEnv(mode, cwd, '')` result, NOT
 *   `process.env` — the apps read their OIDC endpoints through `import.meta.env`, which Vite fills
 *   from `.env` files too. Reading `process.env` would omit the IdP origin from `connect-src`
 *   exactly when OIDC is configured the normal way, blocking the token exchange in production while
 *   dev (no OIDC) looked fine. Defaults to `process.env` only so a bare call still works in tests.
 */
export function viteSecurityHeaders({ mode, port, env = process.env }) {
  return securityHeaders({
    mode,
    wsOrigins: wsOriginsFrom(env),
    idpOrigins: idpOriginsFrom(env),
    // Vite serves HMR over a websocket on the dev server's own host:port by default. Named for both
    // local spellings for the same reason as the SWP socket.
    hmrOrigins: mode === 'dev' ? LOCAL_HOSTS.map((host) => `ws://${host}:${String(port)}`) : [],
  });
}
