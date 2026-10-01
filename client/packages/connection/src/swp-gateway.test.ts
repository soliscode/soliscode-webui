import { describe, expect, it } from 'vitest';

import { resolveSwpGateway } from './swp-gateway.js';

describe('resolveSwpGateway', () => {
  it('defaults to :8080 on the page host, matching the hard-coded behaviour it replaced', () => {
    expect(resolveSwpGateway(undefined, 'http:', 'localhost')).toEqual({
      url: 'ws://localhost:8080/swp',
      allowedOrigins: ['ws://localhost:8080', 'wss://localhost:8080'],
    });
  });

  it('uses wss when the page is served over TLS', () => {
    expect(resolveSwpGateway(undefined, 'https:', 'app.example').url).toBe(
      'wss://app.example:8080/swp'
    );
  });

  it('honours a configured gateway on another port', () => {
    expect(resolveSwpGateway('ws://localhost:8090/swp', 'http:', 'localhost')).toEqual({
      url: 'ws://localhost:8090/swp',
      allowedOrigins: ['ws://localhost:8090', 'wss://localhost:8090'],
    });
  });

  it('treats empty and whitespace as unset, so a blank env var is not a broken URL', () => {
    expect(resolveSwpGateway('', 'http:', 'localhost').url).toBe('ws://localhost:8080/swp');
    expect(resolveSwpGateway('   ', 'http:', 'localhost').url).toBe('ws://localhost:8080/swp');
  });

  it('trims, so a trailing newline from a shell export does not become part of the host', () => {
    expect(resolveSwpGateway('ws://localhost:8090/swp\n', 'http:', 'localhost').url).toBe(
      'ws://localhost:8090/swp'
    );
  });

  /**
   * The allowlist is what stops page or XSS code pointing the socket — and the OIDC token — elsewhere,
   * so it must never come back empty. An empty list is indistinguishable from a correct one until the
   * first OIDC connection is refused, and the symptom then names the check rather than the typo.
   */
  it('throws on an unparseable URL rather than returning an empty allowlist', () => {
    expect(() => resolveSwpGateway('%%%', 'http:', 'localhost')).toThrow(/not a URL/);
  });

  /**
   * The case that found the real hole. `new URL('localhost:8090')` SUCCEEDS — scheme `localhost:`,
   * host empty — so a try/catch alone produced `['ws://', 'wss://']`: an allowlist matching nothing,
   * thrown by nothing. Parseability was never the test.
   */
  it('rejects a bare host:port, which parses as a scheme rather than a host', () => {
    expect(() => resolveSwpGateway('localhost:8090', 'http:', 'localhost')).toThrow(
      /must be ws:\/\/ or wss:\/\//
    );
  });

  /**
   * Documented rather than guarded. `ws:///swp` parses with host `"swp"` — the path segment becomes the
   * authority — so there is no empty-host case to catch for a ws URL (`new URL('ws://')` throws). It is a
   * typo, not an exposure: the allowlist is derived from the SAME url the socket connects to, so the two
   * agree and the failure is a loud DNS error rather than a token going anywhere unintended.
   */
  it('keeps the allowlist consistent with the url even for a malformed authority', () => {
    // Stated as literals. A first version asserted a ternary whose two arms were identical, and which
    // recomputed the implementation's own formula -- it could not have caught `hostname` for `host`.
    const { url, allowedOrigins } = resolveSwpGateway('ws:///swp', 'http:', 'localhost');
    expect(url).toBe('ws:///swp');
    expect(allowedOrigins).toEqual(['ws://swp', 'wss://swp']);
  });

  it('rejects a non-WebSocket scheme', () => {
    expect(() => resolveSwpGateway('http://localhost:8090/swp', 'http:', 'localhost')).toThrow(
      /must be ws:\/\/ or wss:\/\//
    );
  });

  /**
   * The origin allowlist pins the AUTHORITY. A configured gateway must never widen it to another host,
   * which is the failure that would matter: the token would travel there.
   */
  it('never allows an origin other than the configured authority', () => {
    const { allowedOrigins } = resolveSwpGateway(
      'ws://gateway.internal:9000/swp',
      'http:',
      'evil.example'
    );
    expect(allowedOrigins).toEqual(['ws://gateway.internal:9000', 'wss://gateway.internal:9000']);
    expect(allowedOrigins.some((o) => o.includes('evil.example'))).toBe(false);
  });
});
