// Hand-written types for csp.mjs. The implementation is plain ESM so a Vite config can import it
// with no build step (ADR-0025 §3); the app builds run `tsc --noEmit` over their configs, so the
// module needs declarations or every consumer trips TS7016.

export interface CspOptions {
  /** SWP websocket origins. Required and non-empty — the socket is on a different origin from the shell. */
  wsOrigins: string[];
  /** OIDC endpoints (full URLs are fine; they are reduced to origins). Empty when OIDC is unconfigured. */
  idpOrigins?: string[];
  /** `dev` adds exactly the two documented Vite deltas; `preview` is the tested, production-shaped policy. */
  mode?: 'dev' | 'preview';
  /** Dev only: the Vite HMR websocket origin(s). Passing these in `preview` mode throws. */
  hmrOrigins?: string[];
}

/** Reduce a URL to `scheme://host[:port]`. Throws on a scheme-less or non-http(s)/ws(s) value. */
export function toOrigin(value: string): string;

/** Build the `Content-Security-Policy` header value. */
export function buildCsp(opts: CspOptions): string;

/** Companion headers. Deliberately excludes HSTS — only meaningful over TLS, which Vite does not terminate. */
export const SECURITY_HEADERS: Record<string, string>;

/** `SECURITY_HEADERS` plus the built `Content-Security-Policy`. */
export function securityHeaders(opts: CspOptions): Record<string, string>;
