/** OIDC client config for the dev-harness (doc 09). Unset ⇒ dev mode (dev token, no login UI). */
interface ImportMetaEnv {
  /** The SWP gateway URL, e.g. ws://localhost:8090/swp. Defaults to :8080 on the page's host. */
  readonly VITE_SWP_URL?: string;
  readonly VITE_OIDC_AUTH_ENDPOINT?: string;
  readonly VITE_OIDC_TOKEN_ENDPOINT?: string;
  readonly VITE_OIDC_END_SESSION_ENDPOINT?: string;
  readonly VITE_OIDC_CLIENT_ID?: string;
  readonly VITE_OIDC_REDIRECT_URI?: string;
  readonly VITE_OIDC_POST_LOGOUT_REDIRECT_URI?: string;
}

interface ImportMeta {
  readonly env: ImportMetaEnv;
}
