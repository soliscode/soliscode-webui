// Vite glue for the client CSP (ADR-0025, #140).
//
// Both apps use `cspPlugin()` so the policy is derived in ONE place. Keeping this out of csp.mjs
// keeps the policy builder pure and env-free (and therefore trivially testable); everything here is
// the "where do the origins come from" half.
import { buildCsp, SECURITY_HEADERS } from './csp.mjs';

/** The SWP endpoint's port when nothing says otherwise (doc 11 / the monolith's default). */
const DEFAULT_SWP_PORT = 8080;

/**
 * The gateway's `ws`/`wss` origins from `VITE_SWP_URL`, or null when it is unset or unusable.
 *
 * <p>Deriving from the same variable the app uses rather than adding a second knob, because two would
 * be a trap: an operator moving the monolith sets `VITE_SWP_URL`, the app dials the new address, and a
 * CSP still naming the old one makes the browser block the socket — precisely the "block with no
 * explanation" failure the comment below is about.
 *
 * <p><strong>The whole ORIGIN, not just the port.</strong> A first version took only the port and
 * re-attached it to the page's hostname, which silently blocked the two configurations most likely to
 * be set: a gateway on another host (`wss://gateway.internal:9000/swp` → policy said
 * `ws://localhost:9000`) and the canonical TLS shape with no explicit port
 * (`wss://app.example/swp` → policy said `:8080`). The app was correct in both, so the only symptom was
 * a refused socket. `URL.host` carries the port and omits it when it is the scheme default, which is
 * exactly what an origin needs.
 *
 * <p>The Host-header derivation below stays for the UNSET case, where it is the right answer and the
 * reason this is computed per request: the app then builds its URL from `location` at runtime, so
 * `vite --host`, `127.0.0.1` and a LAN IP all have to work. When the variable IS set the app dials it
 * verbatim, regardless of how the page was reached, so the page's host is no longer relevant.
 *
 * <p>An unusable value falls back rather than throwing: this runs inside a Vite config hook, where a
 * throw takes down the dev server with a stack trace far from the typo. The app's own
 * `resolveSwpGateway` throws on the same input, so the mistake is still reported once, where it is
 * actionable.
 */
function configuredWsOrigins(env) {
  const gateway = env.VITE_SWP_URL?.trim();
  if (!gateway) {
    return null;
  }
  try {
    const parsed = new URL(gateway);
    if (parsed.protocol !== 'ws:' && parsed.protocol !== 'wss:') {
      return null;
    }
    return [`ws://${parsed.host}`, `wss://${parsed.host}`];
  } catch {
    return null;
  }
}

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
  const fromGateway = configuredWsOrigins(env);
  if (fromGateway) {
    return fromGateway;
  }
  const { hostname } = parseAuthority(host);
  const port = String(DEFAULT_SWP_PORT);
  return [`ws://${hostname}:${port}`, `wss://${hostname}:${port}`];
}

/** Longest legal DNS name. A Host longer than this is not a host; it is a way to inflate the header. */
const MAX_HOSTNAME = 253;

/** What a Host header may be, in full: a reg-name/IPv4, or a bracketed IPv6 literal, plus a port. */
const AUTHORITY = /^(\[[0-9a-fA-F:.]+\]|[a-zA-Z0-9.-]+)(?::(\d{1,5}))?$/;

/**
 * The Host header, parsed into validated pieces — `{ hostname, port }`, falling back to `localhost`.
 *
 * Host is client-controlled, so this validates rather than trusts. Three properties must hold for
 * *every* value, and an earlier version of this got two of them wrong by checking a prefix token
 * against a character class:
 *
 *  - **Nothing but a hostname reaches the policy string.** `Host: localhost:4173;script-src *` must
 *    not become a `script-src *` directive.
 *  - **The whole value is an authority, not just its first token.** Matching a prefix accepted
 *    `evil.com:bad:4444` (reflected as `ws://evil.com:4444` in dev) and read a bare, unbracketed
 *    `2001:db8::1:4173` as the host `2001`. The pattern is anchored at BOTH ends for that reason.
 *  - **Nothing throws.** This runs in request middleware, so an exception is a 500 rather than a
 *    served page. Character-validity is not host-validity and this is where the character class
 *    failed hardest: `4294967296` and `256.256.256.256` are entirely legal hostname characters that
 *    WHATWG rejects as malformed IPv4, and `:65536` is a legal-looking port no URL will accept. So
 *    the value is put through the *same parser* `toOrigin` will use, and anything it will not take
 *    is rejected here instead of thrown from inside the middleware.
 *
 * The canonical hostname is returned rather than the raw one: it is exactly what the browser's own
 * `location.hostname` will be, and the policy has to name what the app will actually dial.
 *
 * Reflecting the requester's own host is safe — the response only reaches them, and browsers set
 * Host from the URL they were given — but there is no reason to reflect one that is not a host.
 */
function parseAuthority(host) {
  const FALLBACK = { hostname: 'localhost', port: undefined };
  const m = AUTHORITY.exec(host);
  if (!m) {
    return FALLBACK;
  }
  const [, raw, port] = m;
  if (raw === undefined || raw.length > MAX_HOSTNAME) {
    return FALLBACK;
  }
  if (port !== undefined && (Number(port) < 1 || Number(port) > 65535)) {
    return FALLBACK;
  }
  let url;
  try {
    url = new URL(`ws://${raw}`);
  } catch {
    return FALLBACK;
  }
  return { hostname: url.hostname, port };
}

/** `hostname[:port]`, validated — the safe form of the Host header. */
function authorityOf(host) {
  const { hostname, port } = parseAuthority(host);
  return port === undefined ? hostname : `${hostname}:${port}`;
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
