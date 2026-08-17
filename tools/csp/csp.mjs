// The client Content-Security-Policy — ONE definition (ADR-0025, #140).
//
// doc 09 §Server-side hardening has specified a strict CSP since it was written; this is it. The
// policy is built rather than written out as a string because `connect-src` is deployment-specific
// (the SWP socket lives on a different port from the shell, and the IdP is wherever it is), and a
// policy copied per surface will drift — the #138 lesson, applied before the fact.
//
// Consumed by each app's `vite.config.ts` for both `server.headers` (dev) and `preview.headers`
// (what `pnpm e2e` exercises). Plain `.mjs` so a Vite config can import it with no build step.
// Production behind a reverse proxy: doc 11 §Deployment topologies carries the same directives.
//
// Unit tests in csp.test.mjs, run by `pnpm csp:test`. They are the reason a future widening has to
// be deliberate: they assert the dev delta is EXACTLY two entries and that no script relaxation can
// ever appear.

/**
 * Directives that never vary. `default-src 'none'` is the base, so anything not enumerated here
 * fails closed rather than silently inheriting a permissive default. Emission order is ORDER below.
 */
const BASE = {
  // Fail closed. Every fetch type the app actually uses is enumerated below.
  'default-src': ["'none'"],
  // The one directive doc 09 names explicitly. No inline scripts exist in any built HTML and
  // neither app registers a React refresh plugin, so this needs no escape hatch — in dev either.
  'script-src': ["'self'"],
  // No inline event handlers anywhere; free win on top of script-src.
  'script-src-attr': ["'none'"],
  // 'unsafe-inline' is load-bearing and is NOT going away by tidying HTML: AntD's cssinjs, the
  // dialog reduced-motion block, the dock theme and the grid all inject <style> at runtime, and
  // React renders style={{…}} props throughout. A build-time nonce would be a constant, i.e.
  // 'unsafe-inline' wearing a disguise. ADR-0025 §2 has the full reasoning.
  'style-src': ["'self'", "'unsafe-inline'"],
  // No `data:` — there is no toDataURL/data:image path in the codebase. This is also what bounds
  // the metadata-supplied icon `asset` URL in #141, whichever way #141 itself is resolved.
  'img-src': ["'self'"],
  'font-src': ["'self'"],
  // Notification sound assets: `new Audio(ref).play()`. The WebAudio path fetches the same asset,
  // which is connect-src — both are needed or sound breaks in one path but not the other.
  'media-src': ["'self'"],
  // The SharedWorker that owns the entire connection layer. It is emitted as a real same-origin
  // file, not a blob:, so 'self' is sufficient — outside dev, where Vite needs blob: (see below).
  'worker-src': ["'self'"],
  'manifest-src': ["'self'"],
  // Nothing frames anything. Multi-window uses window.open, which these do not govern.
  'frame-src': ["'none'"],
  'child-src': ["'none'"],
  // Blocks <base> hijacking every relative URL on the page.
  'base-uri': ["'none'"],
  'object-src': ["'none'"],
  // No form navigates. OIDC login/logout are location.assign() navigations, which CSP does not
  // restrict, so this does not break Authorization Code + PKCE (ADR-0025 §Constraints 6).
  'form-action': ["'none'"],
  // Nothing embeds this app. An operator who genuinely does can relax it at their proxy.
  'frame-ancestors': ["'none'"],
};

/**
 * Emission order. Written out rather than derived so the header is byte-stable and diffable, and so
 * a new directive has to be placed deliberately. `connect-src` is not in BASE because its sources
 * are deployment-specific, but it belongs here with the rest of the fetch directives.
 */
const ORDER = [
  'default-src',
  'script-src',
  'script-src-attr',
  'style-src',
  'img-src',
  'font-src',
  'media-src',
  'connect-src',
  'worker-src',
  'manifest-src',
  'frame-src',
  'child-src',
  'base-uri',
  'object-src',
  'form-action',
  'frame-ancestors',
];

/**
 * `upgrade-insecure-requests` is deliberately NOT here. It is production-HTTPS only: locally it
 * rewrites the plain `ws://localhost:8080` SWP connection and breaks dev and e2e. It belongs in the
 * proxy config (doc 11), which is also the only place that can know TLS terminates in front.
 */

/**
 * Reduce a URL to the `scheme://host[:port]` form CSP wants. Accepts an already-bare origin.
 * Throws on anything unparseable — a malformed origin silently dropped from `connect-src` would
 * present as "the socket mysteriously fails", which is the worst way to learn about a typo.
 *
 * @param {string} value a full URL or an origin
 * @returns {string} the origin
 */
export function toOrigin(value) {
  let url;
  try {
    url = new URL(value);
  } catch {
    throw new Error(`CSP: not a valid URL or origin: ${JSON.stringify(value)}`);
  }
  // `new URL` alone is not enough of a check: a scheme-less `localhost:8080` parses happily as
  // protocol `localhost:` with an EMPTY hostname, and would emit `localhost://` into the header —
  // a source that matches nothing and fails as "the socket mysteriously stopped working". Require a
  // real host and one of the schemes this policy can meaningfully name.
  const ALLOWED = new Set(['http:', 'https:', 'ws:', 'wss:']);
  // `new URL('https://*.example.com')` parses happily, and a wildcard reaching connect-src would
  // quietly undo the whole point of naming origins. Reject it here rather than trusting callers —
  // the "no wildcards" unit test can only prove it for the inputs it happens to try.
  if (url.hostname.includes('*')) {
    throw new Error(`CSP: wildcard hosts are not allowed: ${JSON.stringify(value)}`);
  }
  if (!url.hostname) {
    throw new Error(
      `CSP: not a valid URL or origin (no host — a scheme-less value like "localhost:8080" parses as a scheme): ${JSON.stringify(value)}`
    );
  }
  if (!ALLOWED.has(url.protocol)) {
    throw new Error(
      `CSP: not a valid URL or origin (scheme ${url.protocol} is not one of http/https/ws/wss): ${JSON.stringify(value)}`
    );
  }
  return url.port
    ? `${url.protocol}//${url.hostname}:${url.port}`
    : `${url.protocol}//${url.hostname}`;
}

/**
 * Build the policy.
 *
 * @param {object} opts
 * @param {string[]} opts.wsOrigins  SWP websocket origins, e.g. ['ws://localhost:8080'] — REQUIRED
 *   and non-empty: the shell and the socket are on different ports, so `'self'` never covers it.
 * @param {string[]} [opts.idpOrigins] OIDC origins the worker fetches (discovery, token, refresh).
 *   Derived from the configured endpoints, which can differ from each other by provider — pass the
 *   endpoints and let this reduce them. Empty when OIDC is not configured (the default dev mode).
 * @param {'dev'|'preview'} [opts.mode] `dev` adds exactly the two documented Vite deltas.
 * @param {string[]} [opts.hmrOrigins] dev only: the Vite HMR websocket origin(s).
 * @returns {string} the Content-Security-Policy header value
 */
export function buildCsp(opts) {
  const { wsOrigins, idpOrigins = [], mode = 'preview', hmrOrigins = [] } = opts;

  if (!Array.isArray(wsOrigins) || wsOrigins.length === 0) {
    throw new Error(
      'CSP: wsOrigins is required and must be non-empty — the SWP socket is on a different origin from the shell, so `self` does not cover it.'
    );
  }
  if (mode !== 'dev' && mode !== 'preview') {
    throw new Error(`CSP: unknown mode ${JSON.stringify(mode)}`);
  }
  if (mode !== 'dev' && hmrOrigins.length > 0) {
    throw new Error(
      'CSP: hmrOrigins is dev-only — the tested policy must not carry a dev allowance.'
    );
  }

  const directives = { ...BASE };

  // connect-src: the SWP socket, the IdP (worker-side discovery/token/refresh), and 'self' for the
  // WebAudio asset fetch. In dev, plus the HMR socket.
  const connect = ["'self'", ...wsOrigins.map(toOrigin), ...idpOrigins.map(toOrigin)];

  if (mode === 'dev') {
    // Delta 1 of 2. Vite's HMR websocket.
    connect.push(...hmrOrigins.map(toOrigin));
    // Delta 2 of 2. Vite's dev client creates a `blob:` SharedWorker for its server-restart ping
    // (`new SharedWorker(URL.createObjectURL(blob))` in vite/dist/client/client.mjs). Without this,
    // worker-src 'self' blocks Vite's restart-recovery path. It is a dev-server artefact and never
    // appears in preview or production.
    directives['worker-src'] = ["'self'", 'blob:'];
  }

  directives['connect-src'] = dedupe(connect);

  return ORDER.map((name) => `${name} ${directives[name].join(' ')}`).join('; ');
}

/** Stable dedupe, first occurrence wins — keeps the header short and diffable. */
function dedupe(values) {
  return [...new Set(values)];
}

/**
 * Headers the shell should carry alongside the CSP. Kept here so the Vite config and doc 11 quote
 * one list. HSTS is NOT here: it is only meaningful over TLS and belongs to whatever terminates it.
 */
export const SECURITY_HEADERS = {
  'X-Content-Type-Options': 'nosniff',
  'Referrer-Policy': 'no-referrer',
  // Deny the legacy framing vector too, for user agents that predate frame-ancestors.
  'X-Frame-Options': 'DENY',
};

/**
 * Everything a Vite `server`/`preview` block needs.
 *
 * @param {Parameters<typeof buildCsp>[0]} opts
 * @returns {Record<string, string>}
 */
export function securityHeaders(opts) {
  return { ...SECURITY_HEADERS, 'Content-Security-Policy': buildCsp(opts) };
}
