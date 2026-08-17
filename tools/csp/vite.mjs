// Vite glue for the client CSP (ADR-0025, #140).
//
// Both apps use `cspPlugin()` so the policy is derived in ONE place. Keeping this out of csp.mjs
// keeps the policy builder pure and env-free (and therefore trivially testable); everything here is
// the "where do the origins come from" half.
import { buildCsp, SECURITY_HEADERS } from './csp.mjs';

/** The SWP endpoint's port (doc 11 / the monolith's default). */
const SWP_PORT = 8080;

/**
 * SWP websocket origins for a page served from `host`.
 *
 * This has to track what the APP actually does, and the app builds its socket URL at runtime from
 * `location.hostname` (each app's `src/shell.tsx`) — so a statically-configured `localhost` would be
 * wrong the moment anyone runs `vite --host` and browses from another machine, or uses `127.0.0.1`
 * instead of `localhost`, or hits a LAN IP. The CSP would then block the socket with no explanation.
 * That is why the policy is computed PER REQUEST from the Host header rather than baked at config
 * time: whatever host served the page is the host the app will dial.
 *
 * `SWP_WS_ORIGINS` overrides entirely, for deployments where the socket is not on the page's host
 * (doc 11 §Security headers).
 */
function wsOriginsFor(host, env) {
  const configured = env.SWP_WS_ORIGINS ?? env.VITE_SWP_WS_ORIGINS;
  if (configured) {
    return configured
      .split(',')
      .map((s) => s.trim())
      .filter(Boolean);
  }
  return [
    `ws://${hostnameOf(host)}:${String(SWP_PORT)}`,
    `wss://${hostnameOf(host)}:${String(SWP_PORT)}`,
  ];
}

/**
 * `hostname[:port]` → `hostname`, leaving a bracketed IPv6 literal intact.
 *
 * The Host header is client-controlled, so this validates rather than trusts. Two things it must
 * not do:
 *
 *  - **Let anything into the policy string.** A `Host: localhost:4173;script-src *` must not become
 *    a `script-src *` directive. Splitting on `:` already defuses that (the port half is dropped),
 *    and the allowlist below means only hostname characters can survive regardless.
 *  - **Throw.** This runs in a request middleware; a malformed or empty Host would otherwise turn a
 *    weird request into a 500 rather than a served page. Anything unrecognisable falls back to
 *    `localhost`, which yields the ordinary local policy.
 *
 * Reflecting the requester's own host is safe — the response only reaches them, and browsers set
 * Host from the URL they were given — but there is no reason to reflect one that is not a hostname.
 */
function hostnameOf(host) {
  const ipv6 = /^\[[0-9a-fA-F:.]+\]/.exec(host);
  if (ipv6) {
    return ipv6[0];
  }
  const name = host.split(':')[0] ?? '';
  return /^[a-zA-Z0-9.-]+$/.test(name) ? name : 'localhost';
}

/** `hostname[:port]` with both halves validated — the safe form of the Host header. */
function authorityOf(host) {
  const name = hostnameOf(host);
  const port = /:(\d{1,5})$/.exec(host)?.[1];
  return port === undefined ? name : `${name}:${port}`;
}

/**
 * OIDC origins the worker may fetch.
 *
 * Derived from the SAME `VITE_OIDC_*` env the app itself reads (each app's `src/oidc-env.ts`), so
 * the policy cannot disagree with the client's actual configuration. All the endpoints are included
 * rather than just the token endpoint: a provider may split token/authorize/logout across hosts, and
 * the cost of naming an origin the app merely navigates to is nil next to the cost of a discovery or
 * refresh call being blocked in production. Absent config (the default local experience) yields none.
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
 * Header set for a page served from `host`.
 *
 * @param {object} opts
 * @param {'dev'|'preview'} opts.mode
 * @param {string} opts.host the request's Host header (`hostname[:port]`)
 * @param {Record<string,string|undefined>} opts.env Vite's `loadEnv(mode, cwd, '')` result, NOT
 *   `process.env` — the apps read their OIDC endpoints through `import.meta.env`, which Vite fills
 *   from `.env` files too. Reading `process.env` would omit the IdP origin from `connect-src`
 *   exactly when OIDC is configured the normal way, blocking the token exchange in production while
 *   dev (no OIDC) looked fine.
 */
export function securityHeadersForHost({ mode, host, env }) {
  return {
    ...SECURITY_HEADERS,
    'Content-Security-Policy': buildCsp({
      mode,
      wsOrigins: wsOriginsFor(host, env),
      idpOrigins: idpOriginsFrom(env),
      // Vite serves HMR over a websocket on the dev server's own host:port — i.e. this one. Built
      // from the VALIDATED parts rather than the raw header: the unvalidated form threw on a
      // malformed Host, which would turn a weird request into a 500 instead of a served page.
      hmrOrigins: mode === 'dev' ? [`ws://${authorityOf(host)}`] : [],
    }),
  };
}

/**
 * The Vite plugin. Sets the headers per request on both the dev and preview servers.
 *
 * A middleware rather than `server.headers`/`preview.headers` because the policy depends on the
 * request's Host (see `wsOriginsFor`), which a static config object cannot know.
 *
 * @param {object} opts
 * @param {Record<string,string|undefined>} opts.env Vite's `loadEnv(mode, cwd, '')` result
 * @returns {import('vite').Plugin}
 */
export function cspPlugin({ env }) {
  const attach = (server, mode) => {
    server.middlewares.use((req, res, next) => {
      const host = req.headers.host ?? 'localhost';
      for (const [name, value] of Object.entries(securityHeadersForHost({ mode, host, env }))) {
        res.setHeader(name, value);
      }
      next();
    });
  };
  return {
    name: 'soliscode-csp',
    configureServer: (server) => {
      attach(server, 'dev');
    },
    configurePreviewServer: (server) => {
      attach(server, 'preview');
    },
  };
}
