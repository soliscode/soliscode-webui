/**
 * Where the SWP gateway is, and which origins the access token may be sent to.
 *
 * The address used to be hard-coded at eight assignment sites across five entry files — eleven literal
 * `8080`s, plus the CSP's own — so an application whose own services use 8080 could not move the
 * monolith without the shell losing the ability to connect (#219).
 *
 * **The derivation lives here, in one place, because it is a security control rather than a
 * convenience.** `worker-core.ts` only honours a window-supplied URL whose origin is on this list —
 * otherwise page or XSS code could point the socket, and with it the OIDC access token, at an
 * attacker. Computing the list beside the URL means the two cannot drift; computing it twice per app
 * is what let them.
 *
 * **The configured value must be BUILD-time.** Callers read it from `import.meta.env`, which Vite
 * substitutes at bundle time, exactly as `oidc-env.ts` does for the token endpoint and for the same
 * stated reason: the worker must not learn a trusted address from a window message. A runtime source
 * — a query parameter, a fetched config, `localStorage` — would defeat the allowlist entirely, since
 * code that can set the allowlist can point the token anywhere.
 */
export interface SwpGateway {
  /** The gateway URL to connect to. */
  readonly url: string;
  /** The origins `worker-core` will accept a window-supplied URL for. */
  readonly allowedOrigins: readonly string[];
}

/** The port the monolith terminates SWP on unless something says otherwise. */
const DEFAULT_PORT = 8080;

/**
 * Resolve the gateway from an optional build-time setting.
 *
 * With nothing configured this reproduces the previous hard-coded behaviour exactly: `:8080` on the
 * page's own host, `ws` or `wss` to match the page protocol so the shell works behind TLS.
 *
 * Both schemes for the resolved authority are allowed, which is also what the hard-coded list did.
 * That is not a widening worth avoiding: anything controlling `wss://host:port` already controls the
 * endpoint, so the authority is the thing the list is really pinning.
 *
 * @param configured `VITE_SWP_URL`, or undefined/empty for the default
 * @param pageProtocol `location.protocol` — `'https:'` selects `wss`
 * @param hostname `location.hostname`
 */
export function resolveSwpGateway(
  configured: string | undefined,
  pageProtocol: string,
  hostname: string
): SwpGateway {
  const url =
    configured !== undefined && configured.trim() !== ''
      ? configured.trim()
      : `${pageProtocol === 'https:' ? 'wss' : 'ws'}://${hostname}:${String(DEFAULT_PORT)}/swp`;
  return { url, allowedOrigins: allowedOriginsFor(url) };
}

/**
 * The `ws` and `wss` origins for a gateway URL's authority.
 *
 * Throws rather than returning a degenerate list, because an empty or hostless allowlist is
 * indistinguishable from a correct one until the first OIDC connection is refused — and the symptom
 * then is `connection endpoint not allowed`, which names the check and not the typo.
 *
 * **Parseability is not the test, and assuming it was is how this went wrong first time.**
 * `new URL('localhost:8090')` SUCCEEDS — scheme `localhost:`, host empty — so a try/catch alone
 * yields `['ws://', 'wss://']`: a list that matches nothing, thrown by nothing. The SCHEME check is
 * what catches that, and it is why it is here.
 *
 * There is deliberately no `host === ''` check, although an earlier version had one: for a `ws:`/`wss:`
 * URL it **cannot fire**. `new URL('ws://')` throws, and `new URL('ws:///swp')` parses with host
 * `"swp"` — the path segment becomes the authority. Probed rather than assumed, and removed rather than
 * kept as a guard that cannot fail.
 *
 * A malformed authority that survives both checks (`ws:///swp` → host `swp`) is a typo, not an
 * exposure: the allowlist is computed FROM the same URL the socket connects to, so the two agree and
 * the failure is a loud DNS error at connect time rather than a token going somewhere unintended.
 */
function allowedOriginsFor(url: string): string[] {
  let parsed: URL;
  try {
    parsed = new URL(url);
  } catch {
    throw new Error(
      `VITE_SWP_URL is not a URL: ${url} — expected something like ws://localhost:8090/swp`
    );
  }
  if (parsed.protocol !== 'ws:' && parsed.protocol !== 'wss:') {
    throw new Error(`VITE_SWP_URL must be ws:// or wss://, got ${parsed.protocol}// in ${url}`);
  }
  return [`ws://${parsed.host}`, `wss://${parsed.host}`];
}
