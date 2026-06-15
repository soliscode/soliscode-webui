/** OIDC client config for the dev-harness (doc 09). Unset ⇒ dev mode (dev token, no login UI). */
interface ImportMetaEnv {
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
