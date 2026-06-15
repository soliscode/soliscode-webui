import type { OidcConfig } from '@soliscode/connection';

/**
 * Builds the dev-harness OIDC config from build-time VITE_OIDC_* env. Both the window entry and the
 * SharedWorker entry call this so they share one trusted, build-time config — the worker must NOT
 * learn its token endpoint from a window message (doc 09; ConnectionWorkerOptions). Returns
 * undefined (⇒ dev mode) unless the required endpoints + client id + redirect URI are all set;
 * the redirect URI is explicit because the worker can't derive the app page URL from its own
 * `self.location` (that points at the worker bundle).
 */
export function readOidcConfig(): OidcConfig | undefined {
  const env = import.meta.env;
  if (
    !env.VITE_OIDC_AUTH_ENDPOINT ||
    !env.VITE_OIDC_TOKEN_ENDPOINT ||
    !env.VITE_OIDC_CLIENT_ID ||
    !env.VITE_OIDC_REDIRECT_URI
  ) {
    return undefined;
  }
  return {
    authorizationEndpoint: env.VITE_OIDC_AUTH_ENDPOINT,
    tokenEndpoint: env.VITE_OIDC_TOKEN_ENDPOINT,
    endSessionEndpoint: env.VITE_OIDC_END_SESSION_ENDPOINT,
    clientId: env.VITE_OIDC_CLIENT_ID,
    redirectUri: env.VITE_OIDC_REDIRECT_URI,
    postLogoutRedirectUri: env.VITE_OIDC_POST_LOGOUT_REDIRECT_URI,
  };
}
