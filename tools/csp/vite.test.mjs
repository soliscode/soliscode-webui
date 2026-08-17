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

    // The list above is all injection-shaped, and passing it only proved the policy survives a
    // semicolon. The shapes that actually broke it were boring: values made entirely of LEGAL
    // hostname characters that are still not hosts. Each of these threw a 500 or named a host
    // nobody asked for, and each is a distinct reason the old prefix-and-character-class check was
    // the wrong shape of check.
    const MALFORMED = [
      // Legal characters, invalid IPv4 — WHATWG rejects these, so building the origin threw.
      ['4294967296:4173', 'a bare integer that overflows IPv4'],
      ['256.256.256.256:4173', 'dotted quad out of range'],
      ['999.999.999.999', 'dotted quad out of range, no port'],
      // A port that is legal-looking and out of range. Only bit dev in the HMR origin, which is
      // exactly the kind of asymmetry a mode-crossed matrix exists to catch.
      ['example.com:65536', 'port above 65535'],
      ['example.com:0', 'port zero'],
      // Not authorities at all. A first-token match accepted both: `evil.com:bad:4444` reached dev
      // as `ws://evil.com:4444`, and an unbracketed IPv6 was read as the host `2001` — which
      // WHATWG then normalised to `0.0.7.209`, a host nothing in the deployment has ever heard of.
      ['evil.com:bad:4444', 'multiple colons: not an authority'],
      ['2001:db8::1:4173', 'bare unbracketed IPv6'],
      ['[::1]evil:4173', 'trailing junk after an IPv6 literal'],
      ['user:pass@evil.com', 'userinfo, which Host may not carry'],
      ['[zz::1]:4173', 'non-hex inside brackets'],
      ['[]:4173', 'empty brackets'],
      ['x'.repeat(300), 'longer than any legal DNS name'],
    ];

    for (const mode of ['dev', 'preview']) {
      for (const [host, why] of MALFORMED) {
        test(`${mode}: ${JSON.stringify(host.slice(0, 24))} (${why}) degrades, and does not throw`, () => {
          const policy = securityHeadersForHost({ mode, host, env: {} })['Content-Security-Policy'];
          assert.equal(policy.split(';').length, 16, `directive count changed: ${policy}`);
          assert.deepEqual(parse(policy)['script-src'], ["'self'"]);
          assert.ok(
            parse(policy)['connect-src'].includes('ws://localhost:8080'),
            'expected the safe localhost fallback'
          );
        });
      }
    }

    // The tests above still only prove it for the values they happen to name — the same objection
    // that sank the "no wildcard source anywhere" test in review. This one asserts the PROPERTY
    // over a generated corpus: whatever the Host is, every connect-src source is either 'self' or a
    // bare ws/wss origin whose host is a hostname. Run against the previous implementation it fails
    // on 156 of these; that is the only reason to believe it is testing anything.
    test('over a generated corpus, no Host can throw or put a non-host into connect-src', () => {
      const names = [
        'localhost',
        '127.0.0.1',
        'example.com',
        'UPPER.CASE',
        '[::1]',
        '[::ffff:127.0.0.1]',
        '4294967296',
        '256.256.256.256',
        '0x7f000001',
        '2001:db8::1',
        'a',
        '-',
        '.',
        '..',
        '---.',
        '.lead',
        'trail.',
        'a_b',
        '*',
        '*.evil.com',
        '',
        '$(whoami)',
        '../../etc/passwd',
        'a b c',
        'x'.repeat(300),
        '[]',
        '[zz::1]',
        ':::',
        '[::1]evil',
        'user:pass@evil.com',
      ];
      const ports = [
        '',
        ':0',
        ':1',
        ':80',
        ':4173',
        ':65535',
        ':65536',
        ':999999',
        ':bad',
        ':-1',
        ':4173;script-src *',
        ':4444:5555',
      ];
      const SAFE = /^(ws|wss):\/\/([a-z0-9.-]+|\[[0-9a-f:.]+\])(:\d{1,5})?$/;

      let checked = 0;
      for (const name of names) {
        for (const port of ports) {
          for (const mode of ['dev', 'preview']) {
            const host = name + port;
            // Not `assert.doesNotThrow`: this must fail with the offending Host in the message.
            let policy;
            try {
              policy = securityHeadersForHost({ mode, host, env: {} })['Content-Security-Policy'];
            } catch (e) {
              assert.fail(`Host ${JSON.stringify(host)} (${mode}) threw: ${e.message}`);
            }
            const where = `${mode} ${JSON.stringify(host)}`;
            assert.equal(policy.split(';').length, 16, `${where}: directive count changed`);
            assert.deepEqual(parse(policy)['script-src'], ["'self'"], `${where}: script-src`);
            assert.ok(!policy.includes('*'), `${where}: wildcard reached the policy`);
            for (const src of parse(policy)['connect-src']) {
              assert.ok(src === "'self'" || SAFE.test(src), `${where}: unsafe source ${src}`);
            }
            checked++;
          }
        }
      }
      assert.equal(checked, names.length * ports.length * 2);
    });

    test('a legitimate but foreign Host is reflected — safe, since the response only reaches it', () => {
      const c = cspFor({ mode: 'preview', host: 'app.internal.example', env: {} });
      assert.ok(c['connect-src'].includes('ws://app.internal.example:8080'));
    });

    // Rejecting malformed hosts must not cost legitimate ones. The canonical form is deliberate:
    // it is what the browser's own location.hostname will be, and the policy has to name the host
    // the app will actually dial.
    test('legitimate hosts survive, canonicalised the way the browser will see them', () => {
      const connect = (host) => cspFor({ mode: 'preview', host, env: {} })['connect-src'];
      assert.ok(connect('[::1]:4173').includes('ws://[::1]:8080'), 'bracketed IPv6');
      assert.ok(connect('UPPER.CASE:80').includes('ws://upper.case:8080'), 'case-folded');
      assert.ok(connect('127.0.0.1:4173').includes('ws://127.0.0.1:8080'), 'IPv4');
      assert.ok(connect('host.example:65535').includes('ws://host.example:8080'), 'max port');
    });
  });

  test('companion headers ride along', () => {
    const h = securityHeadersForHost({ mode: 'preview', host: 'localhost:4173', env: {} });
    assert.equal(h['X-Content-Type-Options'], 'nosniff');
    assert.equal(h['X-Frame-Options'], 'DENY');
  });
});
