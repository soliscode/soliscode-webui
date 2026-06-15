import { describe, expect, it, vi } from 'vitest';

import {
  buildAuthorizeUrl,
  buildLogoutUrl,
  createPkcePair,
  discover,
  exchangeCode,
  randomToken,
  refreshTokens,
  type OidcConfig,
} from './auth.js';

const CONFIG: OidcConfig = {
  issuer: 'https://idp.test/realms/webui',
  authorizationEndpoint: 'https://idp.test/realms/webui/protocol/openid-connect/auth',
  tokenEndpoint: 'https://idp.test/realms/webui/protocol/openid-connect/token',
  endSessionEndpoint: 'https://idp.test/realms/webui/protocol/openid-connect/logout',
  clientId: 'webui',
  redirectUri: 'https://app.test/callback',
  postLogoutRedirectUri: 'https://app.test/',
};

/** A fetch stub that returns the given JSON body and records the request it received. */
function jsonFetch(body: unknown, init: { ok?: boolean; status?: number } = {}) {
  const calls: { url: string; body: string }[] = [];
  const fetchImpl = vi.fn((url: string, options: RequestInit) => {
    calls.push({ url, body: options.body as string });
    return Promise.resolve({
      ok: init.ok ?? true,
      status: init.status ?? 200,
      json: () => Promise.resolve(body),
    } as Response);
  }) as unknown as typeof fetch;
  return { fetchImpl, calls };
}

describe('PKCE', () => {
  it('produces url-safe tokens with no base64 padding', () => {
    const token = randomToken(32);
    expect(token).toMatch(/^[A-Za-z0-9_-]+$/);
    expect(token).not.toContain('=');
  });

  it('derives the S256 challenge as base64url(sha256(verifier))', async () => {
    const pair = await createPkcePair();
    expect(pair.verifier).toMatch(/^[A-Za-z0-9_-]+$/);
    expect(pair.challenge).toMatch(/^[A-Za-z0-9_-]+$/);
    // Recompute the digest independently to confirm the challenge binds the verifier.
    const digest = await globalThis.crypto.subtle.digest(
      'SHA-256',
      new TextEncoder().encode(pair.verifier)
    );
    const expected = Buffer.from(new Uint8Array(digest))
      .toString('base64')
      .replace(/\+/g, '-')
      .replace(/\//g, '_')
      .replace(/=+$/, '');
    expect(pair.challenge).toBe(expected);
  });

  it('generates a distinct verifier each call', async () => {
    const [a, b] = await Promise.all([createPkcePair(), createPkcePair()]);
    expect(a.verifier).not.toBe(b.verifier);
  });
});

describe('authorize URL', () => {
  it('encodes response_type=code, the PKCE challenge, and S256', () => {
    const url = new URL(
      buildAuthorizeUrl(CONFIG, { state: 'st-1', codeChallenge: 'chal', nonce: 'n-1' })
    );
    expect(url.origin + url.pathname).toBe(CONFIG.authorizationEndpoint);
    const q = url.searchParams;
    expect(q.get('response_type')).toBe('code');
    expect(q.get('client_id')).toBe('webui');
    expect(q.get('redirect_uri')).toBe(CONFIG.redirectUri);
    expect(q.get('scope')).toBe('openid profile');
    expect(q.get('state')).toBe('st-1');
    expect(q.get('code_challenge')).toBe('chal');
    expect(q.get('code_challenge_method')).toBe('S256');
    expect(q.get('nonce')).toBe('n-1');
  });
});

describe('logout URL', () => {
  it('includes id_token_hint and post_logout_redirect_uri', () => {
    const url = new URL(buildLogoutUrl(CONFIG, { idToken: 'id-tok' }) ?? '');
    expect(url.searchParams.get('id_token_hint')).toBe('id-tok');
    expect(url.searchParams.get('post_logout_redirect_uri')).toBe('https://app.test/');
    expect(url.searchParams.get('client_id')).toBe('webui');
  });

  it('returns null when the IdP has no end-session endpoint', () => {
    const { endSessionEndpoint, ...rest } = CONFIG;
    void endSessionEndpoint;
    expect(buildLogoutUrl(rest, {})).toBeNull();
  });
});

describe('exchangeCode', () => {
  it('posts the authorization_code grant with the verifier and computes absolute expiry', async () => {
    const { fetchImpl, calls } = jsonFetch({
      access_token: 'at',
      refresh_token: 'rt',
      id_token: 'it',
      expires_in: 300,
    });
    const tokens = await exchangeCode(
      CONFIG,
      { code: 'auth-code', verifier: 'ver-1' },
      { fetchImpl, now: 1_000_000 }
    );

    expect(calls[0]?.url).toBe(CONFIG.tokenEndpoint);
    const form = new URLSearchParams(calls[0]?.body);
    expect(form.get('grant_type')).toBe('authorization_code');
    expect(form.get('code')).toBe('auth-code');
    expect(form.get('code_verifier')).toBe('ver-1');
    expect(form.get('redirect_uri')).toBe(CONFIG.redirectUri);
    expect(form.get('client_id')).toBe('webui');

    expect(tokens.accessToken).toBe('at');
    expect(tokens.refreshToken).toBe('rt');
    expect(tokens.idToken).toBe('it');
    expect(tokens.expiresAt).toBe(1_000_000 + 300_000);
  });

  it('throws on a non-OK token response', async () => {
    const { fetchImpl } = jsonFetch({}, { ok: false, status: 400 });
    await expect(exchangeCode(CONFIG, { code: 'x', verifier: 'y' }, { fetchImpl })).rejects.toThrow(
      /400/
    );
  });

  it('falls back to a short TTL when expires_in is absent', async () => {
    const { fetchImpl } = jsonFetch({ access_token: 'at' });
    const tokens = await exchangeCode(CONFIG, { code: 'x', verifier: 'y' }, { fetchImpl, now: 0 });
    expect(tokens.expiresAt).toBe(300_000);
  });
});

describe('refreshTokens', () => {
  it('posts the refresh_token grant', async () => {
    const { fetchImpl, calls } = jsonFetch({ access_token: 'at2', expires_in: 600 });
    const tokens = await refreshTokens(CONFIG, { refreshToken: 'rt-1' }, { fetchImpl, now: 5_000 });
    const form = new URLSearchParams(calls[0]?.body);
    expect(form.get('grant_type')).toBe('refresh_token');
    expect(form.get('refresh_token')).toBe('rt-1');
    expect(tokens.accessToken).toBe('at2');
    expect(tokens.expiresAt).toBe(5_000 + 600_000);
  });
});

describe('discover', () => {
  it('derives endpoints from the well-known document', async () => {
    const { fetchImpl, calls } = jsonFetch({
      authorization_endpoint: 'https://idp.test/auth',
      token_endpoint: 'https://idp.test/token',
      end_session_endpoint: 'https://idp.test/logout',
    });
    const config = await discover(
      'https://idp.test/',
      { clientId: 'webui', redirectUri: 'https://app.test/callback' },
      { fetchImpl }
    );
    expect(calls[0]?.url).toBe('https://idp.test/.well-known/openid-configuration');
    expect(config.authorizationEndpoint).toBe('https://idp.test/auth');
    expect(config.tokenEndpoint).toBe('https://idp.test/token');
    expect(config.endSessionEndpoint).toBe('https://idp.test/logout');
    expect(config.clientId).toBe('webui');
  });
});
