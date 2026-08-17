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
import { viteSecurityHeaders } from './vite.mjs';

const parse = (p) =>
  Object.fromEntries(
    p.split(';').map((s) => {
      const [n, ...v] = s.trim().split(/\s+/);
      return [n, v];
    })
  );

describe('viteSecurityHeaders', () => {
  test('preview names both local spellings of the SWP socket, no HMR', () => {
    const c = parse(
      viteSecurityHeaders({ mode: 'preview', port: 4173, env: {} })['Content-Security-Policy']
    );
    assert.deepEqual(c['connect-src'], [
      "'self'",
      'ws://localhost:8080',
      'wss://localhost:8080',
      'ws://127.0.0.1:8080',
      'wss://127.0.0.1:8080',
    ]);
    assert.deepEqual(c['worker-src'], ["'self'"]);
  });
  test('dev adds HMR + blob:, nothing else', () => {
    const c = parse(
      viteSecurityHeaders({ mode: 'dev', port: 4174, env: {} })['Content-Security-Policy']
    );
    assert.ok(c['connect-src'].includes('ws://localhost:4174'));
    assert.deepEqual(c['worker-src'], ["'self'", 'blob:']);
    assert.deepEqual(c['script-src'], ["'self'"]);
  });
  test('OIDC env flows into connect-src as origins', () => {
    const c = parse(
      viteSecurityHeaders({
        mode: 'preview',
        port: 4173,
        env: {
          VITE_OIDC_TOKEN_ENDPOINT: 'https://idp.example.com/realms/x/token',
          VITE_OIDC_AUTH_ENDPOINT: 'https://idp.example.com/realms/x/auth',
        },
      })['Content-Security-Policy']
    );
    assert.equal(c['connect-src'].filter((s) => s === 'https://idp.example.com').length, 1);
  });
  test('SWP_WS_ORIGINS overrides the local defaults', () => {
    const c = parse(
      viteSecurityHeaders({
        mode: 'preview',
        port: 4173,
        env: { SWP_WS_ORIGINS: 'wss://api.prod.example.com' },
      })['Content-Security-Policy']
    );
    assert.deepEqual(c['connect-src'], ["'self'", 'wss://api.prod.example.com']);
  });
});
