// Hand-written types for vite.mjs — see csp.d.mts for why these exist.

/**
 * Headers for a Vite `server` (dev) or `preview` block, with the origins derived from env:
 * `SWP_WS_ORIGINS` (or the local defaults) and the app's own `VITE_OIDC_*` configuration.
 */
export function viteSecurityHeaders(opts: {
  mode: 'dev' | 'preview';
  /** The app's own port — dev's HMR websocket rides it. */
  port: number;
  env?: Record<string, string | undefined>;
}): Record<string, string>;
