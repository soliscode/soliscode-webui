// Unit tests for the CSP builder (ADR-0025, #140). Run: `pnpm csp:test`.
//
// Test altitude, per doc 13 and the repo's standing rule: the POLICY is pinned here, at unit level,
// where it is deterministic. The e2e only has to prove the header is really served and the app
// really works under it — things only a browser can answer. Anything that can be decided from the
// policy string belongs in this file, not in Playwright.
//
// The load-bearing tests are the negative ones. A CSP erodes by widening: someone hits a violation,
// adds a source, and the policy quietly stops being worth having. `script-src` can never carry an
// unsafe keyword, and the dev delta is exactly two entries — assert both directly.
import { test, describe } from 'node:test';
import assert from 'node:assert/strict';
import { buildCsp, securityHeaders, toOrigin, SECURITY_HEADERS } from './csp.mjs';
import { securityHeadersForHost } from './vite.mjs';

const WS = ['ws://localhost:8080'];
const IDP = ['https://idp.example.com/realms/webui/protocol/openid-connect/token'];

/** Parse a policy string into { directive: [sources] } so tests assert on structure, not substrings. */
function parse(policy) {
  return Object.fromEntries(
    policy.split(';').map((part) => {
      const [name, ...sources] = part.trim().split(/\s+/);
      return [name, sources];
    })
  );
}

describe('buildCsp — the base policy', () => {
  test('fails closed: default-src is none', () => {
    assert.deepEqual(parse(buildCsp({ wsOrigins: WS }))['default-src'], ["'none'"]);
  });

  test('every directive the app needs is enumerated, so nothing inherits a default', () => {
    const d = parse(buildCsp({ wsOrigins: WS }));
    for (const name of [
      'default-src',
      'script-src',
      'script-src-attr',
      'style-src',
      'img-src',
      'font-src',
      'media-src',
      'connect-src',
      'worker-src',
      'manifest-src',
      'frame-src',
      'child-src',
      'base-uri',
      'object-src',
      'form-action',
      'frame-ancestors',
    ]) {
      assert.ok(d[name], `missing directive: ${name}`);
    }
  });

  test('media-src is present — notification sounds use new Audio()', () => {
    // Regression pin: this directive was absent from the first draft of ADR-0025 and would have
    // shipped a policy that silently broke sound.
    assert.deepEqual(parse(buildCsp({ wsOrigins: WS }))['media-src'], ["'self'"]);
  });

  test('img-src has no data: — no toDataURL/data:image path exists, and it bounds #141', () => {
    assert.deepEqual(parse(buildCsp({ wsOrigins: WS }))['img-src'], ["'self'"]);
  });

  test('nothing may frame or be framed', () => {
    const d = parse(buildCsp({ wsOrigins: WS }));
    assert.deepEqual(d['frame-ancestors'], ["'none'"]);
    assert.deepEqual(d['frame-src'], ["'none'"]);
    assert.deepEqual(d['child-src'], ["'none'"]);
  });

  test('upgrade-insecure-requests is absent — it would rewrite the plain ws:// SWP socket', () => {
    assert.ok(!buildCsp({ wsOrigins: WS }).includes('upgrade-insecure-requests'));
  });

  test('no wildcard source anywhere, in any mode', () => {
    for (const mode of ['preview', 'dev']) {
      const policy = buildCsp({
        wsOrigins: WS,
        idpOrigins: IDP,
        mode,
        hmrOrigins: mode === 'dev' ? ['ws://localhost:4174'] : [],
      });
      for (const [name, sources] of Object.entries(parse(policy))) {
        for (const src of sources) {
          assert.ok(
            (src !== '*' && !src.startsWith('*.') && src !== 'data:') || name === 'worker-src',
            `wildcard/data source ${src} in ${name}`
          );
          assert.ok(!src.includes('*'), `wildcard in ${name}: ${src}`);
        }
      }
    }
  });
});

describe('buildCsp — script-src can never be relaxed', () => {
  // The single most important property in this file. doc 09 names exactly this.
  for (const mode of ['preview', 'dev']) {
    test(`no unsafe keyword in script-src (${mode})`, () => {
      const d = parse(
        buildCsp({
          wsOrigins: WS,
          idpOrigins: IDP,
          mode,
          hmrOrigins: mode === 'dev' ? ['ws://localhost:4174'] : [],
        })
      );
      assert.deepEqual(d['script-src'], ["'self'"]);
      assert.deepEqual(d['script-src-attr'], ["'none'"]);
      for (const bad of [
        "'unsafe-inline'",
        "'unsafe-eval'",
        "'wasm-unsafe-eval'",
        "'strict-dynamic'",
      ]) {
        assert.ok(!d['script-src'].includes(bad), `${bad} reached script-src in ${mode}`);
      }
    });
  }

  test("style-src carries 'unsafe-inline' — deliberate, and scoped to styles only", () => {
    const d = parse(buildCsp({ wsOrigins: WS }));
    assert.deepEqual(d['style-src'], ["'self'", "'unsafe-inline'"]);
  });
});

describe('buildCsp — connect-src is deployment-specific', () => {
  test('the SWP websocket origin is named explicitly', () => {
    // 'self' does NOT cover it: the shell is on 4173/4174 and the socket on 8080.
    const d = parse(buildCsp({ wsOrigins: ['ws://localhost:8080', 'wss://localhost:8080'] }));
    assert.deepEqual(d['connect-src'], ["'self'", 'ws://localhost:8080', 'wss://localhost:8080']);
  });

  test('IdP endpoints are reduced to origins', () => {
    const d = parse(buildCsp({ wsOrigins: WS, idpOrigins: IDP }));
    assert.ok(d['connect-src'].includes('https://idp.example.com'));
    assert.ok(
      !d['connect-src'].some((s) => s.includes('/realms/')),
      'path leaked into connect-src'
    );
  });

  test('two IdP endpoints on one host collapse to a single origin', () => {
    const d = parse(
      buildCsp({
        wsOrigins: WS,
        idpOrigins: [
          'https://idp.example.com/token',
          'https://idp.example.com/.well-known/openid-configuration',
        ],
      })
    );
    assert.equal(d['connect-src'].filter((s) => s === 'https://idp.example.com').length, 1);
  });

  test('endpoints on different hosts are both kept — providers may split them', () => {
    const d = parse(
      buildCsp({
        wsOrigins: WS,
        idpOrigins: [
          'https://token.example.com/t',
          'https://login.example.com/.well-known/openid-configuration',
        ],
      })
    );
    assert.ok(d['connect-src'].includes('https://token.example.com'));
    assert.ok(d['connect-src'].includes('https://login.example.com'));
  });

  test('no IdP configured (the default dev experience) is fine', () => {
    const d = parse(buildCsp({ wsOrigins: WS }));
    assert.deepEqual(d['connect-src'], ["'self'", 'ws://localhost:8080']);
  });

  test('a missing or empty wsOrigins is an error, not a silently useless policy', () => {
    assert.throws(() => buildCsp({}), /wsOrigins is required/);
    assert.throws(() => buildCsp({ wsOrigins: [] }), /wsOrigins is required/);
  });

  test('a malformed origin throws rather than vanishing from the header', () => {
    // `new URL` alone does NOT catch this: a scheme-less `localhost:8080` parses as protocol
    // `localhost:` with an empty host, and would emit `localhost://` — a source matching nothing.
    assert.throws(() => buildCsp({ wsOrigins: ['localhost:8080'] }), /no host/);
    assert.throws(() => buildCsp({ wsOrigins: ['not a url'] }), /not a valid URL or origin/);
    // `file:///…` has no host either, so it trips the host check first; use a scheme that carries
    // one to exercise the scheme check on its own.
    assert.throws(
      () => buildCsp({ wsOrigins: ['ftp://example.com'] }),
      /scheme ftp: is not one of/
    );
    assert.throws(
      () => buildCsp({ wsOrigins: ['file:///etc/passwd'] }),
      /not a valid URL or origin/
    );
  });
});

describe('buildCsp — the dev delta is exactly two entries', () => {
  const preview = buildCsp({ wsOrigins: WS, idpOrigins: IDP, mode: 'preview' });
  const dev = buildCsp({
    wsOrigins: WS,
    idpOrigins: IDP,
    mode: 'dev',
    hmrOrigins: ['ws://localhost:4174'],
  });

  test('delta 1: the HMR websocket, in connect-src', () => {
    assert.deepEqual(
      parse(dev)['connect-src'].filter((s) => !parse(preview)['connect-src'].includes(s)),
      ['ws://localhost:4174']
    );
  });

  test('delta 2: blob: in worker-src, for Vite dev-client restart polling', () => {
    // Vite's dev client does `new SharedWorker(URL.createObjectURL(blob))` for its server-restart
    // ping. Without blob:, worker-src 'self' blocks Vite's recovery path. Dev-only by construction.
    assert.deepEqual(parse(preview)['worker-src'], ["'self'"]);
    assert.deepEqual(parse(dev)['worker-src'], ["'self'", 'blob:']);
  });

  test('and NOTHING else differs between dev and preview', () => {
    const p = parse(preview);
    const d = parse(dev);
    assert.deepEqual(Object.keys(d), Object.keys(p), 'dev added or dropped a directive');
    const differing = Object.keys(p).filter((k) => d[k].join(' ') !== p[k].join(' '));
    assert.deepEqual(differing.sort(), ['connect-src', 'worker-src']);
  });

  test('preview refuses to carry a dev allowance', () => {
    assert.throws(
      () => buildCsp({ wsOrigins: WS, mode: 'preview', hmrOrigins: ['ws://localhost:4174'] }),
      /dev-only/
    );
  });

  test('an unknown mode is an error', () => {
    assert.throws(() => buildCsp({ wsOrigins: WS, mode: 'production' }), /unknown mode/);
  });
});

describe('toOrigin', () => {
  test('drops path, query and fragment', () => {
    assert.equal(
      toOrigin('https://idp.example.com/realms/x/token?a=1#f'),
      'https://idp.example.com'
    );
  });
  test('keeps a non-default port', () => {
    assert.equal(toOrigin('ws://localhost:8080/swp'), 'ws://localhost:8080');
  });
  test('accepts a bare origin unchanged', () => {
    assert.equal(toOrigin('wss://api.example.com'), 'wss://api.example.com');
  });

  // The shapes a real deployment actually produces. Each of these silently emitting the WRONG
  // source would present as "the socket/IdP is blocked for no reason", so pin the normalisation.
  test('keeps IPv6 hosts bracketed', () => {
    assert.equal(toOrigin('ws://[::1]:8080/swp'), 'ws://[::1]:8080');
  });
  test('drops an explicit DEFAULT port — CSP treats it as equivalent', () => {
    assert.equal(toOrigin('https://idp.example.com:443/token'), 'https://idp.example.com');
    assert.equal(toOrigin('wss://api.example.com:443/swp'), 'wss://api.example.com');
  });
  test('lowercases scheme and host', () => {
    assert.equal(toOrigin('HTTPS://Example.COM'), 'https://example.com');
  });
  test('strips userinfo — credentials in a CSP source would be nonsense', () => {
    assert.equal(toOrigin('https://user:secret@idp.example.com/token'), 'https://idp.example.com');
  });
});

describe('securityHeaders', () => {
  test('carries the CSP plus the companion headers', () => {
    const h = securityHeaders({ wsOrigins: WS });
    assert.equal(h['X-Content-Type-Options'], 'nosniff');
    assert.equal(h['Referrer-Policy'], 'no-referrer');
    assert.equal(h['X-Frame-Options'], 'DENY');
    assert.ok(h['Content-Security-Policy'].startsWith("default-src 'none'"));
  });

  test('HSTS is NOT set here — it is only meaningful over TLS, which Vite does not terminate', () => {
    assert.ok(
      !Object.keys(SECURITY_HEADERS).some((k) => k.toLowerCase() === 'strict-transport-security')
    );
  });
});

test('the CSP port follows VITE_SWP_URL, so one variable moves app and policy together', () => {
  // Two knobs would be a trap: the app dials 8090 from VITE_SWP_URL while a policy still naming 8080
  // makes the browser block the socket -- the "block with no explanation" this module warns about.
  const d = parse(
    securityHeadersForHost({
      mode: 'dev',
      host: 'localhost:4173',
      env: { VITE_SWP_URL: 'ws://localhost:8090/swp' },
    })['Content-Security-Policy']
  );
  assert.ok(d['connect-src'].includes('ws://localhost:8090'), d['connect-src'].join(' '));
  assert.ok(d['connect-src'].includes('wss://localhost:8090'), d['connect-src'].join(' '));
  assert.ok(
    !d['connect-src'].includes('ws://localhost:8080'),
    'the old port must be GONE, or the policy allows both and proves nothing'
  );
});

test('a gateway on ANOTHER HOST is named in full, not re-attached to the page host', () => {
  // The first version took only the port, so this produced `ws://localhost:9000` and the browser
  // blocked a socket the app was dialling correctly.
  const d = parse(
    securityHeadersForHost({
      mode: 'dev',
      host: 'localhost:4173',
      env: { VITE_SWP_URL: 'wss://gateway.internal:9000/swp' },
    })['Content-Security-Policy']
  );
  assert.ok(d['connect-src'].includes('wss://gateway.internal:9000'), d['connect-src'].join(' '));
  assert.ok(
    !d['connect-src'].some((o) => o.includes('localhost:9000')),
    d['connect-src'].join(' ')
  );
});

test('a gateway on a SCHEME-DEFAULT port keeps that, rather than gaining :8080', () => {
  // `wss://app.example/swp` is the canonical TLS shape -- same proxy as the shell -- and therefore the
  // likeliest non-default value anyone sets. The port-only version emitted `:8080` for it.
  const d = parse(
    securityHeadersForHost({
      mode: 'dev',
      host: 'app.example',
      env: { VITE_SWP_URL: 'wss://app.example/swp' },
    })['Content-Security-Policy']
  );
  assert.ok(d['connect-src'].includes('wss://app.example'), d['connect-src'].join(' '));
  assert.ok(!d['connect-src'].some((o) => o.includes('8080')), d['connect-src'].join(' '));
});

test('SWP_WS_ORIGINS still wins over VITE_SWP_URL', () => {
  // The only new interaction this change creates, and the one an operator hits. Unpinned, a future
  // reorder of the two branches is a silent widening.
  const d = parse(
    securityHeadersForHost({
      mode: 'dev',
      host: 'localhost:4173',
      env: { SWP_WS_ORIGINS: 'wss://gw.example:9000', VITE_SWP_URL: 'ws://localhost:8090/swp' },
    })['Content-Security-Policy']
  );
  assert.ok(d['connect-src'].includes('wss://gw.example:9000'), d['connect-src'].join(' '));
  assert.ok(!d['connect-src'].some((o) => o.includes('8090')), d['connect-src'].join(' '));
});

test('a non-WebSocket VITE_SWP_URL falls back rather than naming its port', () => {
  // The app's own resolver throws on this; the policy must not quietly half-honour it.
  const d = parse(
    securityHeadersForHost({
      mode: 'dev',
      host: 'localhost:4173',
      env: { VITE_SWP_URL: 'http://localhost:8090/swp' },
    })['Content-Security-Policy']
  );
  assert.ok(d['connect-src'].includes('ws://localhost:8080'), d['connect-src'].join(' '));
  assert.ok(!d['connect-src'].some((o) => o.includes('8090')), d['connect-src'].join(' '));
});

test('an unparseable VITE_SWP_URL falls back rather than taking down the dev server', () => {
  // It runs in a Vite config hook, so a throw here surfaces far from the typo. The app's own resolver
  // throws on the same input, which is where the mistake is actionable.
  const d = parse(
    securityHeadersForHost({
      mode: 'dev',
      host: 'localhost:4173',
      env: { VITE_SWP_URL: '%%%' },
    })['Content-Security-Policy']
  );
  assert.ok(d['connect-src'].includes('ws://localhost:8080'), d['connect-src'].join(' '));
});
