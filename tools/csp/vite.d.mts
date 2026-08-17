// Hand-written types for vite.mjs — see csp.d.mts for why these exist.
import type { Plugin } from 'vite';

/** Header set for a page served from `host` (`hostname[:port]`, per the request's Host header). */
export function securityHeadersForHost(opts: {
  mode: 'dev' | 'preview';
  host: string;
  /** Vite's `loadEnv(mode, cwd, '')` result — NOT `process.env`. */
  env: Record<string, string | undefined>;
}): Record<string, string>;

/**
 * Vite plugin emitting the security headers per request on the dev and preview servers. Per
 * request, not via static `headers` config, because the SWP origin follows the page's own host.
 */
export function cspPlugin(opts: { env: Record<string, string | undefined> }): Plugin;
