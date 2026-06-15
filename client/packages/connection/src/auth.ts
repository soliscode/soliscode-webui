/**
 * OIDC Authorization Code + PKCE core (doc 09 §Authentication). Pure and environment-agnostic — no
 * DOM, no `window`, no module-level state — so the SharedWorker can run the security-critical
 * code-for-token exchange and refresh while the window only ever handles the redirect. All effects
 * (HTTP, randomness, clock) are injected, which also makes the flow exhaustively unit-testable.
 *
 * Tokens produced here are held ONLY in the worker (see worker-core); they never touch
 * `localStorage`, cookies, or window code after the exchange. The browser never sees a client
 * secret — PKCE replaces it.
 */

/** Static OIDC client configuration the app shell supplies (doc 09). No client secret in browsers. */
export interface OidcConfig {
  /** Issuer URL (informational; used by {@link discover} to derive endpoints if needed). */
  issuer?: string;
  authorizationEndpoint: string;
  tokenEndpoint: string;
  /** RP-initiated logout endpoint (`end_session_endpoint`); optional if the IdP has none. */
  endSessionEndpoint?: string;
  clientId: string;
  redirectUri: string;
  /** Where the IdP returns the browser after logout. */
  postLogoutRedirectUri?: string;
  /** Space-delimited scopes; defaults to `openid profile`. */
  scope?: string;
}

/** Tokens held in the worker. `expiresAt` is an absolute epoch-ms deadline for the access token. */
export interface TokenSet {
  accessToken: string;
  refreshToken?: string;
  idToken?: string;
  /** Absolute expiry (epoch ms) of the access token; used to schedule refresh ahead of time. */
  expiresAt: number;
}

/** The PKCE pair: the secret `verifier` stays client-side; the `challenge` goes to the IdP. */
export interface PkcePair {
  verifier: string;
  challenge: string;
}

/** OIDC token endpoint response (RFC 6749 §5.1 + OIDC). */
interface TokenResponse {
  access_token: string;
  token_type?: string;
  expires_in?: number;
  refresh_token?: string;
  id_token?: string;
  scope?: string;
}

type FetchLike = typeof fetch;

const DEFAULT_SCOPE = 'openid profile';
/** Assume a short-lived token if the IdP omits `expires_in`, so refresh still fires. */
const FALLBACK_TTL_SECONDS = 300;

const crypto: Crypto = globalThis.crypto;

/** RFC 4648 §5 base64url (no padding) of raw bytes. */
function base64UrlEncode(bytes: Uint8Array): string {
  let binary = '';
  for (const b of bytes) {
    binary += String.fromCharCode(b);
  }
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

/** A URL-safe random string of `byteLength` bytes of entropy (used for the verifier + state). */
export function randomToken(byteLength = 32): string {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  return base64UrlEncode(bytes);
}

/** Creates a PKCE verifier/challenge pair using S256 (the only method we offer). */
export async function createPkcePair(): Promise<PkcePair> {
  const verifier = randomToken(32);
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(verifier));
  return { verifier, challenge: base64UrlEncode(new Uint8Array(digest)) };
}

/** Builds the IdP authorize URL for a full-page redirect (Authorization Code + PKCE, S256). */
export function buildAuthorizeUrl(
  config: OidcConfig,
  params: { state: string; codeChallenge: string; nonce?: string }
): string {
  const url = new URL(config.authorizationEndpoint);
  const query = url.searchParams;
  query.set('response_type', 'code');
  query.set('client_id', config.clientId);
  query.set('redirect_uri', config.redirectUri);
  query.set('scope', config.scope ?? DEFAULT_SCOPE);
  query.set('state', params.state);
  query.set('code_challenge', params.codeChallenge);
  query.set('code_challenge_method', 'S256');
  if (params.nonce) {
    query.set('nonce', params.nonce);
  }
  return url.toString();
}

/** Builds the RP-initiated logout URL, or null if the IdP exposes no end-session endpoint. */
export function buildLogoutUrl(config: OidcConfig, params: { idToken?: string }): string | null {
  if (!config.endSessionEndpoint) {
    return null;
  }
  const url = new URL(config.endSessionEndpoint);
  if (params.idToken) {
    url.searchParams.set('id_token_hint', params.idToken);
  }
  if (config.postLogoutRedirectUri) {
    url.searchParams.set('post_logout_redirect_uri', config.postLogoutRedirectUri);
  }
  url.searchParams.set('client_id', config.clientId);
  return url.toString();
}

/** Maps a token endpoint response to a {@link TokenSet}, computing the absolute expiry. */
function toTokenSet(body: TokenResponse, now: number): TokenSet {
  const ttl = body.expires_in ?? FALLBACK_TTL_SECONDS;
  return {
    accessToken: body.access_token,
    refreshToken: body.refresh_token,
    idToken: body.id_token,
    expiresAt: now + ttl * 1000,
  };
}

async function postToken(
  config: OidcConfig,
  form: Record<string, string>,
  deps: { fetchImpl?: FetchLike; now?: number }
): Promise<TokenSet> {
  const fetchImpl = deps.fetchImpl ?? fetch;
  const response = await fetchImpl(config.tokenEndpoint, {
    method: 'POST',
    headers: { 'content-type': 'application/x-www-form-urlencoded', accept: 'application/json' },
    body: new URLSearchParams(form).toString(),
  });
  if (!response.ok) {
    throw new Error(`token endpoint ${String(response.status)}`);
  }
  const body = (await response.json()) as TokenResponse;
  if (!body.access_token) {
    throw new Error('token response missing access_token');
  }
  return toTokenSet(body, deps.now ?? Date.now());
}

/** Exchanges an authorization code (with its PKCE verifier) for tokens — runs in the worker. */
export function exchangeCode(
  config: OidcConfig,
  params: { code: string; verifier: string },
  deps: { fetchImpl?: FetchLike; now?: number } = {}
): Promise<TokenSet> {
  return postToken(
    config,
    {
      grant_type: 'authorization_code',
      code: params.code,
      redirect_uri: config.redirectUri,
      client_id: config.clientId,
      code_verifier: params.verifier,
    },
    deps
  );
}

/** Refreshes tokens with a refresh_token grant — runs in the worker ahead of access-token expiry. */
export function refreshTokens(
  config: OidcConfig,
  params: { refreshToken: string },
  deps: { fetchImpl?: FetchLike; now?: number } = {}
): Promise<TokenSet> {
  return postToken(
    config,
    {
      grant_type: 'refresh_token',
      refresh_token: params.refreshToken,
      client_id: config.clientId,
    },
    deps
  );
}

/** Fetches OIDC discovery metadata and derives an {@link OidcConfig} (endpoints from `issuer`). */
export async function discover(
  issuer: string,
  client: { clientId: string; redirectUri: string; postLogoutRedirectUri?: string; scope?: string },
  deps: { fetchImpl?: FetchLike } = {}
): Promise<OidcConfig> {
  const fetchImpl = deps.fetchImpl ?? fetch;
  const wellKnown = `${issuer.replace(/\/$/, '')}/.well-known/openid-configuration`;
  const response = await fetchImpl(wellKnown, { headers: { accept: 'application/json' } });
  if (!response.ok) {
    throw new Error(`discovery ${String(response.status)}`);
  }
  const doc = (await response.json()) as {
    authorization_endpoint: string;
    token_endpoint: string;
    end_session_endpoint?: string;
  };
  return {
    issuer,
    authorizationEndpoint: doc.authorization_endpoint,
    tokenEndpoint: doc.token_endpoint,
    endSessionEndpoint: doc.end_session_endpoint,
    clientId: client.clientId,
    redirectUri: client.redirectUri,
    postLogoutRedirectUri: client.postLogoutRedirectUri,
    scope: client.scope,
  };
}
