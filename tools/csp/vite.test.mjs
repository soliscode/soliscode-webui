// Unit tests for the Vite CSP glue (ADR-0025, #140). Run: `pnpm csp:test`.
//
// csp.test.mjs pins the POLICY; this pins where the origins come from — the half that reads env and
// is therefore the half that goes wrong silently in a deployment nobody runs locally.
//
// Importing the module at all is load-bearing: `tools/` is outside what `pnpm lint` and
// `pnpm typecheck` cover (eslint runs per-package), so these tests are the only thing that parses
// these files. They caught a `*/` inside a block comment closing it early.
import { test, describe } from 'node:test';
import assert from 'node:assert/strict';
import { securityHeadersForHost } from './vite.mjs';

const parse = (p) =>
  Object.fromEntries(
    p.split(';').map((s) => {
      const [n, ...v] = s.trim().split(/\s+/);
      return [n, v];
    })
  );

const cspFor = (opts) => parse(securityHeadersForHost(opts)['Content-Security-Policy']);

describe('securityHeadersForHost', () => {
  test('the SWP origin follows the PAGE host, which is what the app dials', () => {
    // The app builds its socket URL from location.hostname, so a baked-in `localhost` would block
    // the socket for anyone using `vite --host` or a LAN address. This is that coupling, pinned.
    const c = cspFor({ mode: 'preview', host: '192.168.1.50:4173', env: {} });
    assert.deepEqual(c['connect-src'], [
      "'self'",
      'ws://192.168.1.50:8080',
      'wss://192.168.1.50:8080',
    ]);
  });

  test('127.0.0.1 and localhost each get their own origin — they are not the same to CSP', () => {
    assert.ok(
      cspFor({ mode: 'preview', host: '127.0.0.1:4173', env: {} })['connect-src'].includes(
        'ws://127.0.0.1:8080'
      )
    );
    assert.ok(
      cspFor({ mode: 'preview', host: 'localhost:4173', env: {} })['connect-src'].includes(
        'ws://localhost:8080'
      )
    );
  });

  test('a bracketed IPv6 host survives the port strip', () => {
    assert.ok(
      cspFor({ mode: 'preview', host: '[::1]:4173', env: {} })['connect-src'].includes(
        'ws://[::1]:8080'
      )
    );
  });

  test('a host with no port still works', () => {
    assert.ok(
      cspFor({ mode: 'preview', host: 'app.example.com', env: {} })['connect-src'].includes(
        'wss://app.example.com:8080'
      )
    );
  });

  test('dev adds the HMR socket on the page host, plus blob: workers — and nothing else', () => {
    const dev = cspFor({ mode: 'dev', host: 'localhost:4174', env: {} });
    const preview = cspFor({ mode: 'preview', host: 'localhost:4174', env: {} });
    assert.ok(dev['connect-src'].includes('ws://localhost:4174'));
    assert.deepEqual(dev['worker-src'], ["'self'", 'blob:']);
    assert.deepEqual(preview['worker-src'], ["'self'"]);
    assert.deepEqual(dev['script-src'], ["'self'"]);
    const differing = Object.keys(preview).filter((k) => dev[k].join(' ') !== preview[k].join(' '));
    assert.deepEqual(differing.sort(), ['connect-src', 'worker-src']);
  });

  test('OIDC env flows into connect-src as origins, deduped', () => {
    const c = cspFor({
      mode: 'preview',
      host: 'localhost:4173',
      env: {
        VITE_OIDC_TOKEN_ENDPOINT: 'https://idp.example.com/realms/x/token',
        VITE_OIDC_AUTH_ENDPOINT: 'https://idp.example.com/realms/x/auth',
      },
    });
    assert.equal(c['connect-src'].filter((s) => s === 'https://idp.example.com').length, 1);
  });

  test('SWP_WS_ORIGINS overrides the host-derived default entirely', () => {
    const c = cspFor({
      mode: 'preview',
      host: 'localhost:4173',
      env: { SWP_WS_ORIGINS: 'wss://swp.prod.example.com' },
    });
    assert.deepEqual(c['connect-src'], ["'self'", 'wss://swp.prod.example.com']);
  });

  // The Host header is CLIENT-CONTROLLED. Two properties must hold for every value: nothing can
  // reach the policy string that is not a hostname, and nothing throws (this runs in a request
  // middleware, so a throw is a 500 rather than a served page).
  describe('a hostile or malformed Host header', () => {
    const HOSTILE = [
      'localhost:4173;script-src *',
      "localhost'; script-src *; '",
      'a b c',
      '',
      '$(whoami)',
      '../../etc/passwd',
    ];

    for (const mode of ['dev', 'preview']) {
      for (const host of HOSTILE) {
        test(`${mode}: ${JSON.stringify(host)} degrades to localhost without throwing`, () => {
          const policy = securityHeadersForHost({ mode, host, env: {} })['Content-Security-Policy'];
          // Directive count is the injection canary: a smuggled `;script-src *` would add one.
          assert.equal(policy.split(';').length, 16, `directive count changed: ${policy}`);
          assert.deepEqual(parse(policy)['script-src'], ["'self'"]);
          assert.ok(
            parse(policy)['connect-src'].includes('ws://localhost:8080'),
            'expected the safe localhost fallback'
          );
        });
      }
    }

    test('a legitimate but foreign Host is reflected — safe, since the response only reaches it', () => {
      const c = cspFor({ mode: 'preview', host: 'app.internal.example', env: {} });
      assert.ok(c['connect-src'].includes('ws://app.internal.example:8080'));
    });
  });

  test('companion headers ride along', () => {
    const h = securityHeadersForHost({ mode: 'preview', host: 'localhost:4173', env: {} });
    assert.equal(h['X-Content-Type-Options'], 'nosniff');
    assert.equal(h['X-Frame-Options'], 'DENY');
  });
});
