import { resolveSwpGateway, type SwpGateway } from '@soliscode/connection';

/**
 * The SWP gateway for this app, from build-time `VITE_SWP_URL` (default `:8080` on the page's host).
 *
 * Read here rather than in `@soliscode/connection` because `import.meta.env` is substituted by Vite in
 * the code it transforms — app code — so a library reading it would depend on whether the dependency
 * was pre-bundled. Same split, and the same reason, as `oidc-env.ts`.
 *
 * Both the window entry and the SharedWorker entry call this, so the URL and the origin allowlist come
 * from one trusted build-time value. That is the property `worker-core` depends on: it refuses a
 * window-supplied URL whose origin is not on the list, which is what stops page or XSS code pointing
 * the socket — and the OIDC access token — somewhere else.
 *
 * <p><strong>Changing this needs every tab closed, not a reload.</strong> A SharedWorker left over from
 * the previous build keeps the old allowlist, so in OIDC mode the reloaded page's new URL is refused
 * with `connection endpoint not allowed` — a diagnostic that names the check rather than the staleness.
 */
export function readSwpGateway(): SwpGateway {
  return resolveSwpGateway(
    import.meta.env.VITE_SWP_URL,
    self.location.protocol,
    self.location.hostname
  );
}
