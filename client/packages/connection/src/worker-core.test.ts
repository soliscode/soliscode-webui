import { create } from '@bufbuild/protobuf';
import {
  ByeSchema,
  decodeProto,
  encodeProto,
  type Hello,
  MsgType,
  type TokenRefresh,
} from '@soliscode/protocol';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { AuthMessage, OidcConfig, PortRequest } from './index.js';
import { runConnectionWorker } from './worker-core.js';

const OIDC: OidcConfig = {
  authorizationEndpoint: 'https://idp.test/auth',
  tokenEndpoint: 'https://idp.test/token',
  endSessionEndpoint: 'https://idp.test/logout',
  clientId: 'webui',
  redirectUri: 'https://app.test/callback',
};

/** Controllable fake WebSocket: records sent bytes, lets the test drive open/message/close. */
class FakeWebSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static instances: FakeWebSocket[] = [];

  binaryType = 'blob';
  readyState = FakeWebSocket.CONNECTING;
  onopen: (() => void) | null = null;
  onmessage: ((e: { data: ArrayBuffer }) => void) | null = null;
  onclose: (() => void) | null = null;
  readonly sent: Uint8Array[] = [];

  constructor(readonly url: string) {
    FakeWebSocket.instances.push(this);
  }

  send(data: ArrayBuffer): void {
    this.sent.push(new Uint8Array(data));
  }

  close(): void {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.();
  }

  // Test drivers:
  open(): void {
    this.readyState = FakeWebSocket.OPEN;
    this.onopen?.();
  }
  emit(bytes: Uint8Array): void {
    this.onmessage?.({ data: bytes.buffer as ArrayBuffer });
  }
}

/** A fake window port: captures worker→window posts, lets the test push window→worker requests. */
function fakePort() {
  const posted: unknown[] = [];
  let onmessage: ((e: MessageEvent) => void) | null = null;
  const port = {
    start: vi.fn(),
    postMessage: (m: unknown) => posted.push(m),
    set onmessage(cb: ((e: MessageEvent) => void) | null) {
      onmessage = cb;
    },
    get onmessage() {
      return onmessage;
    },
  };
  const send = (request: PortRequest): void => onmessage?.({ data: request } as MessageEvent);
  return { port: port as unknown as MessagePort, posted, send };
}

/** Boots the worker (OIDC mode by default), attaches one window port, returns the drivers. */
function bootWorker(opts: { oidc?: OidcConfig; allowedWsOrigins?: string[] } = { oidc: OIDC }) {
  const scope: { onconnect: ((e: MessageEvent) => void) | null } = { onconnect: null };
  runConnectionWorker(scope, {
    oidc: opts.oidc,
    allowedWsOrigins: opts.allowedWsOrigins ?? ['ws://x'],
  });
  const { port, posted, send } = fakePort();
  const event = { ports: [port] } as unknown as MessageEvent;
  scope.onconnect?.(event);
  return { posted, send };
}

/** The nth fake socket the worker opened (throws if it never connected). */
function socket(index = 0): FakeWebSocket {
  const ws = FakeWebSocket.instances[index];
  if (!ws) {
    throw new Error(`no socket at index ${String(index)}`);
  }
  return ws;
}

function tokenFetch(...bodies: Record<string, unknown>[]) {
  let call = 0;
  return vi.fn(() => {
    const body = bodies[Math.min(call, bodies.length - 1)];
    call += 1;
    return Promise.resolve({
      ok: true,
      status: 200,
      json: () => Promise.resolve(body),
    } as Response);
  }) as unknown as typeof fetch;
}

function authStates(posted: unknown[]): string[] {
  return posted
    .filter(
      (m): m is AuthMessage =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'auth'
    )
    .map((m) => m.state);
}

/** Decodes the worker's last sent frame so the test can inspect type + payload. */
function lastFrame(sent: Uint8Array[]) {
  const bytes = sent.at(-1);
  if (!bytes) {
    throw new Error('no frame sent');
  }
  return decodeProto(bytes);
}

describe('worker token custody', () => {
  beforeEach(() => {
    FakeWebSocket.instances = [];
    vi.stubGlobal('WebSocket', FakeWebSocket);
    vi.useFakeTimers();
    vi.setSystemTime(0);
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });

  it('dev mode connects immediately and sends the dev token in HELLO', () => {
    const { send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev-xyz' });

    expect(FakeWebSocket.instances).toHaveLength(1);
    const ws = socket();
    ws.open();
    const hello = lastFrame(ws.sent);
    expect(hello.type).toBe(MsgType.HELLO);
    expect((hello.payload as Hello).token).toBe('dev-xyz');
  });

  it('OIDC mode waits for login, exchanges the code, then HELLOs with the access token', async () => {
    vi.stubGlobal(
      'fetch',
      tokenFetch({ access_token: 'access-1', refresh_token: 'r1', expires_in: 300 })
    );
    const { posted, send } = bootWorker();

    // No token yet ⇒ unauthenticated, no socket.
    send({ type: 'start', url: 'ws://x/swp' });
    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(authStates(posted)).toContain('unauthenticated');

    // The window hands over the redirect code; the worker exchanges it (worker-side fetch).
    send({ type: 'authExchange', code: 'auth-code', verifier: 'v1' });
    await vi.advanceTimersByTimeAsync(0);

    expect(authStates(posted)).toEqual(expect.arrayContaining(['authenticating', 'authenticated']));
    expect(FakeWebSocket.instances).toHaveLength(1);
    const ws = socket();
    ws.open();
    expect((lastFrame(ws.sent).payload as Hello).token).toBe('access-1');
  });

  it('refreshes the token ahead of expiry and sends TOKEN_REFRESH', async () => {
    vi.stubGlobal(
      'fetch',
      tokenFetch(
        { access_token: 'access-1', refresh_token: 'r1', expires_in: 300 },
        { access_token: 'access-2', refresh_token: 'r2', expires_in: 300 }
      )
    );
    const { send } = bootWorker();
    send({ type: 'start', url: 'ws://x/swp' });
    send({ type: 'authExchange', code: 'c', verifier: 'v' });
    await vi.advanceTimersByTimeAsync(0);
    socket().open();

    // expires_in=300s, skew=30s ⇒ refresh fires at 270s.
    await vi.advanceTimersByTimeAsync(270_000);

    const refresh = lastFrame(socket().sent);
    expect(refresh.type).toBe(MsgType.TOKEN_REFRESH);
    expect((refresh.payload as TokenRefresh).token).toBe('access-2');
  });

  it('logout sends BYE, closes the socket, and goes unauthenticated', async () => {
    vi.stubGlobal(
      'fetch',
      tokenFetch({ access_token: 'access-1', refresh_token: 'r1', expires_in: 300 })
    );
    const { posted, send } = bootWorker();
    send({ type: 'start', url: 'ws://x/swp' });
    send({ type: 'authExchange', code: 'c', verifier: 'v' });
    await vi.advanceTimersByTimeAsync(0);
    const ws = socket();
    ws.open();

    send({ type: 'logout' });
    expect(lastFrame(ws.sent).type).toBe(MsgType.BYE);
    expect(ws.readyState).toBe(FakeWebSocket.CLOSED);
    expect(authStates(posted).at(-1)).toBe('unauthenticated');
  });

  it('marks auth expired when the server sends BYE', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    const ws = socket();
    ws.open();

    ws.emit(
      encodeProto({
        seq: 1n,
        type: MsgType.BYE,
        subId: 0,
        correlation: 0n,
        payload: create(ByeSchema, { reason: 'AUTH_EXPIRED' }),
      })
    );
    expect(authStates(posted).at(-1)).toBe('expired');
  });

  it('refuses to send the token to a WS origin not on the trusted allowlist', async () => {
    vi.stubGlobal('fetch', tokenFetch({ access_token: 'a', refresh_token: 'r', expires_in: 300 }));
    const { posted, send } = bootWorker({ oidc: OIDC, allowedWsOrigins: ['ws://trusted'] });
    // Page/XSS code points the socket at an attacker — the worker must not connect there.
    send({ type: 'start', url: 'ws://evil/swp' });
    send({ type: 'authExchange', code: 'c', verifier: 'v' });
    await vi.advanceTimersByTimeAsync(0);
    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(authStates(posted).at(-1)).toBe('unauthenticated');
  });

  it('discards an exchange/refresh that resolves after logout (race)', async () => {
    vi.stubGlobal('fetch', tokenFetch({ access_token: 'a', refresh_token: 'r', expires_in: 300 }));
    const { posted, send } = bootWorker();
    send({ type: 'start', url: 'ws://x/swp' });
    send({ type: 'authExchange', code: 'c', verifier: 'v' }); // exchange now in flight
    send({ type: 'logout' }); // logout before it resolves
    await vi.advanceTimersByTimeAsync(0); // exchange resolves — must be dropped
    expect(FakeWebSocket.instances).toHaveLength(0);
    expect(authStates(posted).at(-1)).toBe('unauthenticated');
  });

  it('clears tokens on server BYE so a later start does not auto-authenticate', async () => {
    vi.stubGlobal('fetch', tokenFetch({ access_token: 'a', refresh_token: 'r', expires_in: 300 }));
    const { posted, send } = bootWorker();
    send({ type: 'start', url: 'ws://x/swp' });
    send({ type: 'authExchange', code: 'c', verifier: 'v' });
    await vi.advanceTimersByTimeAsync(0);
    socket().open();
    socket().emit(
      encodeProto({
        seq: 1n,
        type: MsgType.BYE,
        subId: 0,
        correlation: 0n,
        payload: create(ByeSchema, { reason: 'AUTH_EXPIRED' }),
      })
    );
    expect(authStates(posted).at(-1)).toBe('expired');

    // A fresh window starts: with the stale token cleared it must NOT silently reconnect.
    const before = FakeWebSocket.instances.length;
    send({ type: 'start', url: 'ws://x/swp' });
    expect(authStates(posted).at(-1)).toBe('unauthenticated');
    expect(FakeWebSocket.instances).toHaveLength(before);
  });

  it('keeps refreshing when the IdP omits refresh_token on refresh (non-rotating)', async () => {
    vi.stubGlobal(
      'fetch',
      tokenFetch(
        { access_token: 'a1', refresh_token: 'r1', expires_in: 300 },
        { access_token: 'a2', expires_in: 300 }, // no refresh_token ⇒ reuse r1
        { access_token: 'a3', expires_in: 300 }
      )
    );
    const { send } = bootWorker();
    send({ type: 'start', url: 'ws://x/swp' });
    send({ type: 'authExchange', code: 'c', verifier: 'v' });
    await vi.advanceTimersByTimeAsync(0);
    socket().open();

    await vi.advanceTimersByTimeAsync(270_000); // refresh 1 → a2 (response carried no refresh_token)
    expect((lastFrame(socket().sent).payload as TokenRefresh).token).toBe('a2');

    await vi.advanceTimersByTimeAsync(270_000); // refresh 2 must still fire (r1 reused) → a3
    expect((lastFrame(socket().sent).payload as TokenRefresh).token).toBe('a3');
  });
});
