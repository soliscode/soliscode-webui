import { create } from '@bufbuild/protobuf';
import {
  type ActionLog,
  ByeSchema,
  type ClientMetrics,
  type Command,
  CommandAckSchema,
  CommandRejectSchema,
  CommandResultSchema,
  CommandTimeoutSchema,
  decodeProto,
  DeltaSchema,
  encodeProto,
  ErrorCode,
  ErrorSchema,
  ActionParamsErrorSchema,
  ActionParamsSchema,
  FieldValueSchema,
  type Hello,
  ListValueSchema,
  type Locate,
  LocatedSchema,
  type ActionParamsGet,
  type MetadataGet,
  MetadataSchema,
  MetadataUpdateSchema,
  MsgType,
  NotificationGapSchema,
  NotificationSchema,
  NotificationsSchema,
  PROTOCOL_VERSION,
  type Range,
  RangedSchema,
  Severity,
  ResumedSchema,
  ResumeVerdict,
  type Subscribe,
  SubscribedSchema,
  SubscribeRejectSchema,
  type SubscribeUpdate,
  type TokenRefresh,
  WelcomeSchema,
  type WsPut,
  WsResultSchema,
} from '@soliscode/protocol';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type {
  AuthMessage,
  CommandMessage,
  LinkContextMessage,
  NotificationMessage,
  OidcConfig,
  PortRequest,
  SubMessage,
} from './index.js';
import type { HostScope } from './host-port.js';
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
  onclose: ((event?: { reason?: string }) => void) | null = null;
  onerror: (() => void) | null = null;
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
  /** The server closes with a reason (the reason is all a client of another major can read). */
  closeFromServer(reason: string): void {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.({ reason });
  }
  /** Chromium's CSP block: `error`, and no `close` ever follows (#319). */
  failWithoutClose(): void {
    this.readyState = FakeWebSocket.CLOSED;
    this.onerror?.();
  }
  /** No server: `error`, then `close` (1006), the order a browser fires them. */
  failThenClose(): void {
    this.readyState = FakeWebSocket.CLOSED;
    this.onerror?.();
    this.onclose?.({ reason: '' });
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
  const scope: HostScope = { onconnect: null };
  runConnectionWorker(scope, {
    oidc: opts.oidc,
    allowedWsOrigins: opts.allowedWsOrigins ?? ['ws://x'],
  });
  const { port, posted, send } = fakePort();
  const event = { ports: [port] };
  scope.onconnect?.(event);
  return { posted, send };
}

/** Boot a dev-mode worker with TWO windows attached to the same SharedWorker (cross-window fan-out, #99). */
function bootTwoWindows() {
  const scope: HostScope = { onconnect: null };
  runConnectionWorker(scope, { oidc: undefined, allowedWsOrigins: ['ws://x'] });
  const a = fakePort();
  scope.onconnect?.({ ports: [a.port] });
  const b = fakePort();
  scope.onconnect?.({ ports: [b.port] });
  return { a, b };
}

/** The `resourceChanged` message posted to a window, if any (#99 cross-window settings sync). */
function resourceChanged(
  posted: unknown[]
): { resource?: string; id?: string; document?: string } | undefined {
  return posted.find(
    (m) =>
      typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'resourceChanged'
  ) as { resource?: string; id?: string; document?: string } | undefined;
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

  // #251: `client.ver` is the build-time constant, not a literal. vitest.config.ts defines it as a
  // value no build produces, so this fails if the frame hard-codes a version again.
  it('HELLO carries the build-time client version', () => {
    const { send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    const ws = socket();
    ws.open();
    const hello = lastFrame(ws.sent);
    expect(hello.type).toBe(MsgType.HELLO);
    expect((hello.payload as Hello).client?.ver).toBe('9.9.9-test');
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

/** A server→worker frame for the test to deliver via FakeWebSocket.emit. */
function serverFrame(
  seq: number,
  type: MsgType,
  subId: number,
  payload: ReturnType<typeof create>,
  correlation = 0n
) {
  return encodeProto({ seq: BigInt(seq), type, subId, correlation, payload });
}

function sentTypes(ws: FakeWebSocket): MsgType[] {
  return ws.sent.map((b) => decodeProto(b).type);
}

function tableStatusStates(posted: unknown[], subId: number): string[] {
  return posted
    .filter(
      (m): m is Extract<SubMessage, { kind: 'tableStatus' }> =>
        typeof m === 'object' &&
        m !== null &&
        (m as { kind?: string }).kind === 'tableStatus' &&
        (m as { subId?: number }).subId === subId
    )
    .map((m) => m.status.state);
}

describe('worker tree (hierarchy) subscriptions', () => {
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

  /** Boots dev mode and completes the handshake; returns the window drivers. */
  function connectDev() {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );
    return drivers;
  }

  it('SUBSCRIBE carries the hierarchy descriptor + the initial expand set', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: {
        tableRef: 'tree',
        first: 0,
        last: 9,
        hierarchyParentKey: 'parent',
        hierarchyExpand: ['a'],
      },
    });
    const sub = lastFrame(socket().sent).payload as Subscribe;
    expect(sub.hierarchy?.parentKey).toBe('parent');
    expect(sub.hierarchyExpand).toEqual(['a']);
  });

  it('a sort-only SUBSCRIBE_UPDATE preserves the remembered expand set (full-state)', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: { tableRef: 'tree', hierarchyParentKey: 'parent', hierarchyExpand: ['a'] },
    });
    drivers.send({ type: 'subscribeUpdate', subId: 7, sort: [{ column: 'id', dir: 'desc' }] });
    const update = lastFrame(socket().sent).payload as SubscribeUpdate;
    expect(update.sort.map((s) => s.column)).toEqual(['id']);
    expect(update.hierarchyExpand).toEqual(['a']); // not collapsed by a re-sort
  });

  it('an expand-only SUBSCRIBE_UPDATE preserves the remembered sort (full-state)', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: {
        tableRef: 'tree',
        sort: [{ column: 'id', dir: 'asc' }],
        hierarchyParentKey: 'parent',
      },
    });
    drivers.send({ type: 'subscribeUpdate', subId: 7, expandedKeys: ['a', 'a-1'] });
    const update = lastFrame(socket().sent).payload as SubscribeUpdate;
    expect(update.hierarchyExpand).toEqual(['a', 'a-1']);
    expect(update.sort.map((s) => s.column)).toEqual(['id']); // sort survives an expand
  });

  it('a GAP re-subscribe restores the descriptor + the LATEST expand set', async () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: { tableRef: 'tree', hierarchyParentKey: 'parent', hierarchyExpand: ['a'] },
    });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 2n }))
    );
    drivers.send({ type: 'subscribeUpdate', subId: 7, expandedKeys: ['a', 'a-1'] }); // expand deeper
    socket().close(); // drop
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.GAP }] })
      )
    );
    const resub = socket(1)
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.SUBSCRIBE);
    expect(resub).toBeDefined();
    const sub = resub?.payload as Subscribe | undefined;
    expect(sub?.hierarchy?.parentKey).toBe('parent');
    expect(sub?.hierarchyExpand).toEqual(['a', 'a-1']); // the post-expand state, not the original
  });

  it('a fresh-session WELCOME re-subscribe restores the latest expand', async () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: { tableRef: 'tree', hierarchyParentKey: 'parent', hierarchyExpand: ['a'] },
    });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 2n }))
    );
    drivers.send({ type: 'subscribeUpdate', subId: 7, expandedKeys: ['a', 'a-1'] });
    socket().close();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    // Reconnect yields a FRESH session (WELCOME, not RESUMED) ⇒ re-subscribe everything from the spec.
    socket(1).emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-2', resumeToken: 'r-2' })
      )
    );
    const resub = socket(1)
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.SUBSCRIBE);
    const sub = resub?.payload as Subscribe | undefined;
    expect(sub?.hierarchy?.parentKey).toBe('parent');
    expect(sub?.hierarchyExpand).toEqual(['a', 'a-1']);
  });

  it('buffers an expand change made during the reconnect window and applies it on resume', async () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: { tableRef: 'tree', hierarchyParentKey: 'parent', hierarchyExpand: ['a'] },
    });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 2n }))
    );
    socket().close(); // drop FIRST — the socket is gone when the update arrives
    drivers.send({ type: 'subscribeUpdate', subId: 7, expandedKeys: ['a', 'a-1'] }); // mid-outage
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    // CONTINUOUS resume keeps the (stale) server sub; the buffered update flushes to correct it.
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.CONTINUOUS }] })
      )
    );
    const update = socket(1)
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.SUBSCRIBE_UPDATE);
    expect(update).toBeDefined();
    expect((update?.payload as SubscribeUpdate | undefined)?.hierarchyExpand).toEqual(['a', 'a-1']);
  });

  it('updateExpanded([]) collapses all yet preserves the sort (full-state)', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'subscribe',
      subId: 7,
      spec: {
        tableRef: 'tree',
        sort: [{ column: 'id', dir: 'asc' }],
        hierarchyParentKey: 'parent',
        hierarchyExpand: ['a'],
      },
    });
    drivers.send({ type: 'subscribeUpdate', subId: 7, expandedKeys: [] }); // collapse all
    const update = lastFrame(socket().sent).payload as SubscribeUpdate;
    expect(update.hierarchyExpand).toEqual([]);
    expect(update.sort.map((s) => s.column)).toEqual(['id']);
  });
});

describe('worker LOCATE (full-table type-ahead, #53)', () => {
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

  function connectDev(capabilities: string[] = ['locate']) {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1', capabilities }))
    );
    return drivers;
  }

  it('propagates the WELCOME capabilities to the window connected status', () => {
    const { posted } = connectDev(['locate']);
    const connected = posted.find(
      (m): m is { state: string; capabilities?: string[] } =>
        typeof m === 'object' && m !== null && (m as { state?: string }).state === 'connected'
    );
    expect(connected?.capabilities).toEqual(['locate']);
  });

  it('sends a LOCATE frame on the sub_id envelope and routes LOCATED back by correlation', () => {
    const drivers = connectDev();
    drivers.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } }); // this window owns sub 7
    drivers.send({
      type: 'locate',
      subId: 7,
      correlation: 42,
      column: 'symbol',
      prefix: 'SIM05',
      fromIndex: 0,
      forward: true,
    });

    const frame = lastFrame(socket().sent);
    expect(frame.type).toBe(MsgType.LOCATE);
    expect(frame.subId).toBe(7); // rides the subscription's sub_id, not the control lane
    const locate = frame.payload as Locate;
    expect(locate.query.case).toBe('prefix');
    const prefix = locate.query.case === 'prefix' ? locate.query.value : undefined;
    expect(prefix).toMatchObject({
      column: 'symbol',
      prefix: 'SIM05',
      fromIndex: 0,
      forward: true,
    });

    // Reply on the worker-assigned wire correlation; the window sees ITS own correlation (42) back.
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.LOCATED,
        subId: 7,
        correlation: frame.correlation,
        payload: create(LocatedSchema, { found: true, index: 5000, key: 'SIM05000' }),
      })
    );
    const { posted } = drivers;
    expect(posted).toContainEqual({
      kind: 'located',
      correlation: 42,
      found: true,
      index: 5000,
      key: 'SIM05000',
    });
  });

  it('rejects a LOCATE for a sub_id this window does not own (no frame, found=false)', () => {
    const drivers = connectDev();
    drivers.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    const before = sentTypes(socket()).length;
    // sub 8 was never subscribed by this port — a SharedWorker peer must not query another's subscription.
    drivers.send({
      type: 'locate',
      subId: 8,
      correlation: 3,
      column: 'symbol',
      prefix: 'SIM',
      fromIndex: 0,
      forward: true,
    });
    expect(drivers.posted).toContainEqual({
      kind: 'located',
      correlation: 3,
      found: false,
      index: 0,
      key: '',
    });
    // No LOCATE frame left the socket for the unowned sub.
    expect(sentTypes(socket())).toHaveLength(before);
    expect(sentTypes(socket())).not.toContain(MsgType.LOCATE);
  });

  it('sends a RANGE frame on the sub_id envelope and routes RANGED back by correlation', () => {
    const drivers = connectDev(['range']);
    drivers.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } }); // this window owns sub 7
    drivers.send({
      type: 'range',
      subId: 7,
      correlation: 55,
      anchorKey: 'SIM00010',
      targetKey: 'SIM00005',
    });

    const frame = lastFrame(socket().sent);
    expect(frame.type).toBe(MsgType.RANGE);
    expect(frame.subId).toBe(7); // rides the subscription's sub_id, not the control lane
    expect(frame.payload as Range).toMatchObject({ anchorKey: 'SIM00010', targetKey: 'SIM00005' });

    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.RANGED,
        subId: 7,
        correlation: frame.correlation,
        payload: create(RangedSchema, {
          resolved: true,
          keys: ['SIM00005', 'SIM00006'],
          truncated: false,
          spanCount: 2,
        }),
      })
    );
    expect(drivers.posted).toContainEqual({
      kind: 'ranged',
      correlation: 55,
      resolved: true,
      keys: ['SIM00005', 'SIM00006'],
      truncated: false,
      spanCount: 2,
    });
  });

  it('rejects a RANGE for a sub_id this window does not own (no frame, resolved=false)', () => {
    const drivers = connectDev(['range']);
    drivers.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    const before = sentTypes(socket()).length;
    // sub 8 was never subscribed by this port — a SharedWorker peer must not query another's subscription.
    drivers.send({ type: 'range', subId: 8, correlation: 4, anchorKey: 'a', targetKey: 'b' });
    expect(drivers.posted).toContainEqual({
      kind: 'ranged',
      correlation: 4,
      resolved: false,
      keys: [],
      truncated: false,
      spanCount: 0,
    });
    expect(sentTypes(socket())).toHaveLength(before);
    expect(sentTypes(socket())).not.toContain(MsgType.RANGE);
  });

  it('sends ACTION_PARAMS_GET on CONTROL sub 0 and routes the reply back by correlation', () => {
    // Control sub 0, unlike LOCATE: the request names a table and a selection rather than addressing
    // a live subscription, so there is no sub_id to ride — nor one for a peer window to own.
    const drivers = connectDev();
    drivers.send({
      type: 'actionParams',
      correlation: 77,
      action: 'view:panel.blotter/grid#cancel-order',
      tableRef: 'blotter',
      selectionKeys: ['O-1'],
      metadataVersion: '3',
      metadataEtag: 'W/"abc"',
      // A value that is NOT the layer's own floor or cap, so the assertion below cannot be satisfied
      // by a hard-coded constant — only by actually forwarding what the window asked for.
      deadlineMs: 9_500,
    });
    const frame = lastFrame(socket().sent);
    expect(frame.type).toBe(MsgType.ACTION_PARAMS_GET);
    expect(frame.subId).toBe(0);
    expect(frame.payload as ActionParamsGet).toMatchObject({
      action: 'view:panel.blotter/grid#cancel-order',
      tableRef: 'blotter',
      selectionKeys: ['O-1'],
      metadataVersion: '3',
      // The caller's deadline REACHES THE WIRE (1.17). `toMatchObject` is a subset match, so leaving
      // this out let the forwarding line be deleted with all 291 tests still green — and the server
      // would silently revert to pre-1.17 behaviour for every request.
      deadlineMs: 9_500,
    });

    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.ACTION_PARAMS,
        subId: 0,
        correlation: frame.correlation,
        payload: create(ActionParamsSchema, {
          defaults: {
            qty: create(FieldValueSchema, { value: { case: 'int64Value', value: 100n } }),
          },
          options: {
            venue: create(ListValueSchema, {
              values: [
                create(FieldValueSchema, { value: { case: 'stringValue', value: 'LSE' } }),
                create(FieldValueSchema, { value: { case: 'stringValue', value: 'XETR' } }),
              ],
            }),
          },
        }),
      })
    );
    expect(drivers.posted).toContainEqual({
      kind: 'actionParams',
      correlation: 77, // the window's own, not the worker's wire correlation
      outcome: 'ok',
      defaults: { qty: { t: 'int64', v: 100n } },
      options: { venue: ['LSE', 'XETR'] },
      code: '',
      message: '',
    });
  });

  it('decodes a default with the COMMAND carrier, not the row-cell one', () => {
    // Same `map<string, FieldValue>`, two decoders, and only one of them is right here: a default is
    // about to be submitted as a command param. The row-cell decoder narrows int64 to a JS number —
    // silently wrong past 2^53, which is exactly the range of the ids commands carry — and flattens a
    // `listValue` to `''`, prefilling a `list` param with an empty string.
    const drivers = connectDev();
    drivers.send({
      type: 'actionParams',
      correlation: 79,
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '',
      metadataEtag: '',
      deadlineMs: 8_000,
    });
    const frame = lastFrame(socket().sent);
    const beyondDouble = 9007199254740993n; // 2^53 + 1: the first integer a double cannot hold
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.ACTION_PARAMS,
        subId: 0,
        correlation: frame.correlation,
        payload: create(ActionParamsSchema, {
          defaults: {
            orderId: create(FieldValueSchema, {
              value: { case: 'int64Value', value: beyondDouble },
            }),
            legs: create(FieldValueSchema, {
              value: {
                case: 'listValue',
                value: create(ListValueSchema, {
                  values: [
                    create(FieldValueSchema, { value: { case: 'stringValue', value: 'A' } }),
                    create(FieldValueSchema, { value: { case: 'stringValue', value: 'B' } }),
                  ],
                }),
              },
            }),
          },
        }),
      })
    );
    const reply = drivers.posted.find((m) => (m as { kind?: string }).kind === 'actionParams') as
      | { defaults: Record<string, unknown> }
      | undefined;
    expect(reply?.defaults).toEqual({
      orderId: { t: 'int64', v: beyondDouble },
      legs: {
        t: 'list',
        v: [
          { t: 'string', v: 'A' },
          { t: 'string', v: 'B' },
        ],
      },
    });
  });

  it('keeps only the STRING arms of an option list', () => {
    // A server cannot widen what an option may be by answering with a float — the same rule the
    // interpreter applies to a DECLARED enum set, so the two cannot disagree about it.
    const drivers = connectDev();
    drivers.send({
      type: 'actionParams',
      correlation: 78,
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '',
      metadataEtag: '',
      deadlineMs: 8_000,
    });
    const frame = lastFrame(socket().sent);
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.ACTION_PARAMS,
        subId: 0,
        correlation: frame.correlation,
        payload: create(ActionParamsSchema, {
          options: {
            venue: create(ListValueSchema, {
              values: [
                create(FieldValueSchema, { value: { case: 'stringValue', value: 'LSE' } }),
                create(FieldValueSchema, { value: { case: 'float64Value', value: 1.5 } }),
              ],
            }),
          },
        }),
      })
    );
    const reply = drivers.posted.find((m) => (m as { kind?: string }).kind === 'actionParams') as
      | { options: Record<string, string[]> }
      | undefined;
    expect(reply?.options).toEqual({ venue: ['LSE'] });
  });

  it('routes an ACTION_PARAMS error through as an error outcome', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'actionParams',
      correlation: 79,
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '',
      metadataEtag: '',
      deadlineMs: 8_000,
    });
    const frame = lastFrame(socket().sent);
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.ACTION_PARAMS,
        subId: 0,
        correlation: frame.correlation,
        payload: create(ActionParamsSchema, {
          error: create(ActionParamsErrorSchema, {
            code: 'ACTION_PARAMS_UNKNOWN_ACTION',
            message: 'no such action',
          }),
        }),
      })
    );
    expect(drivers.posted).toContainEqual({
      kind: 'actionParams',
      correlation: 79,
      outcome: 'error',
      defaults: {},
      options: {},
      code: 'ACTION_PARAMS_UNKNOWN_ACTION',
      message: 'no such action',
    });
  });

  it('replies ERROR at once for an ACTION_PARAMS_GET while disconnected — never unsupported', () => {
    // Disconnected, the server's capability is unknown. Answering `unsupported` would claim the
    // deployment lacks the feature and silently downgrade the surface instead of failing it closed.
    const drivers = bootWorker({});
    drivers.send({
      type: 'actionParams',
      correlation: 80,
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '',
      metadataEtag: '',
      deadlineMs: 8_000,
    });
    expect(drivers.posted).toContainEqual({
      kind: 'actionParams',
      correlation: 80,
      outcome: 'error',
      defaults: {},
      options: {},
      code: 'ACTION_PARAMS_DISCONNECTED',
      message: 'not connected',
    });
  });

  it('replies found=false at once for a LOCATE issued while disconnected (never queues)', () => {
    const drivers = bootWorker({}); // never connected — no ready socket
    drivers.send({
      type: 'locate',
      subId: 7,
      correlation: 9,
      column: 'symbol',
      prefix: 'SIM',
      fromIndex: 0,
      forward: true,
    });
    expect(drivers.posted).toContainEqual({
      kind: 'located',
      correlation: 9,
      found: false,
      index: 0,
      key: '',
    });
    // No socket was ever opened, so nothing could have been sent.
    expect(FakeWebSocket.instances).toHaveLength(0);
  });
});

describe('worker reconnect + resume', () => {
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

  /** Boots dev mode, connects, subscribes sub 7, tracks acks, then drops the socket. */
  function connectSubscribeAndDrop() {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );
    drivers.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices', first: 0, last: 9 } });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 3n }))
    );
    socket().emit(serverFrame(6, MsgType.DELTA, 7, create(DeltaSchema, { totalRows: 3n })));
    socket().close(); // unexpected drop
    return drivers;
  }

  it('reconnects after a drop and HELLOs with the resume token + per-stream acks', async () => {
    connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250); // first backoff
    expect(FakeWebSocket.instances).toHaveLength(2);
    socket(1).open();

    const hello = decodeProto(socket(1).sent[0] ?? new Uint8Array());
    expect(hello.type).toBe(MsgType.HELLO);
    const resume = (hello.payload as Hello).resume;
    expect(resume?.sessionToken).toBe('r-1');
    expect(resume?.lastSeq[7]).toBe(6n); // highest data seq for sub 7
    expect(resume?.controlSeq).toBe(1n); // WELCOME was the only control frame
  });

  it('forceReconnect drops the socket and reconnects with the resume token (kill-and-resume gate)', async () => {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1' })
      )
    );
    expect(FakeWebSocket.instances).toHaveLength(1);

    // The diagnostic drops the live socket; the worker reconnects (not a fresh session).
    drivers.send({ type: 'forceReconnect' });
    expect(socket(0).readyState).toBe(FakeWebSocket.CLOSED);

    await vi.advanceTimersByTimeAsync(250); // first backoff
    expect(FakeWebSocket.instances).toHaveLength(2);
    socket(1).open();
    const hello = decodeProto(socket(1).sent[0] ?? new Uint8Array());
    expect(hello.type).toBe(MsgType.HELLO);
    expect((hello.payload as Hello).resume?.sessionToken).toBe('r-1'); // resumed, not re-authed
  });

  it('re-subscribes a stream the server reports as GAP on resume', async () => {
    connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.GAP }] })
      )
    );
    // The gapped sub is re-subscribed on the new socket (the HELLO is index 0).
    expect(sentTypes(socket(1)).filter((t) => t === MsgType.SUBSCRIBE)).toHaveLength(1);
  });

  it('signals the window to re-snapshot (resnapshot message) when a stream GAPs on resume', async () => {
    const drivers = connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.GAP }] })
      )
    );
    expect(drivers.posted).toContainEqual({ kind: 'resnapshot', subId: 7 });
  });

  it('does NOT signal a re-snapshot for a CONTINUOUS (non-gapped) stream', async () => {
    const drivers = connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.CONTINUOUS }] })
      )
    );
    expect(drivers.posted).not.toContainEqual({ kind: 'resnapshot', subId: 7 });
  });

  it('does NOT re-subscribe a stream the server reports as CONTINUOUS', async () => {
    connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.CONTINUOUS }] })
      )
    );
    expect(sentTypes(socket(1)).filter((t) => t === MsgType.SUBSCRIBE)).toHaveLength(0);
  });

  it('re-subscribes a remembered stream the server OMITS from RESUMED (dropped server-side, #45/#100)', async () => {
    connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    // RESUMED lists no data subs — sub 7 was dropped server-side while we were away (e.g. a STALE
    // schema-change drop) and its terminal reject was lost to the disconnect. resume() lists every
    // server-side sub, so an unlisted-but-remembered sub is truly gone: re-subscribe it, don't orphan it.
    socket(1).emit(serverFrame(7, MsgType.RESUMED, 0, create(ResumedSchema, { subs: [] })));
    expect(sentTypes(socket(1)).filter((t) => t === MsgType.SUBSCRIBE)).toHaveLength(1);
  });

  it('re-subscribes everything when the reconnect yields a fresh session (WELCOME, not RESUMED)', async () => {
    connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    // Server lost the session ⇒ a fresh WELCOME instead of RESUMED ⇒ re-subscribe all.
    socket(1).emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-2', resumeToken: 'r-2' })
      )
    );
    expect(sentTypes(socket(1)).filter((t) => t === MsgType.SUBSCRIBE)).toHaveLength(1);
  });

  it('signals a re-snapshot per stream on a fresh-session reconnect (WELCOME, not RESUMED)', async () => {
    const drivers = connectSubscribeAndDrop();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-2', resumeToken: 'r-2' })
      )
    );
    expect(drivers.posted).toContainEqual({ kind: 'resnapshot', subId: 7 });
  });

  it('marks subscriptions stale on drop and live again on resume', async () => {
    const { posted } = connectSubscribeAndDrop();
    expect(tableStatusStates(posted, 7)).toContain('stale');
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.CONTINUOUS }] })
      )
    );
    expect(tableStatusStates(posted, 7).at(-1)).toBe('live');
  });

  it('does not re-subscribe a stream that was rejected', async () => {
    const { send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    send({ type: 'subscribe', subId: 8, spec: { tableRef: 'prices' } });
    socket().emit(
      serverFrame(
        5,
        MsgType.SUBSCRIBE_REJECT,
        7,
        create(SubscribeRejectSchema, { code: 1, message: 'no' })
      )
    );
    socket().close();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-2' }))
    );
    const resubbed = socket(1)
      .sent.map((b) => decodeProto(b))
      .filter((f) => f.type === MsgType.SUBSCRIBE)
      .map((f) => f.subId);
    expect(resubbed).toEqual([8]); // the rejected sub 7 is forgotten, not re-subscribed
  });

  it('forgets subscriptions on logout so a new session does not re-subscribe them', () => {
    const { send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    send({ type: 'logout' });

    // A brand-new session on the same worker must not carry the logged-out subscription.
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(1).open();
    socket(1).emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-2' }))
    );
    expect(sentTypes(socket(1)).filter((t) => t === MsgType.SUBSCRIBE)).toHaveLength(0);
  });

  it('drops a subscribe arriving after logout (cannot resurrect forgotten state)', () => {
    const { send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    send({ type: 'logout' });
    const sentBefore = socket().sent.length;
    // A late subscribe (between logout and the async close) must be dropped, not processed/buffered.
    send({ type: 'subscribe', subId: 9, spec: { tableRef: 'prices' } });
    expect(socket().sent.length).toBe(sentBefore);
  });

  it('forwards METADATA_GET and routes the METADATA reply back by correlation', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    send({ type: 'metadataGet', correlation: 99, appId: 'app', etag: 'e1' });
    const request = socket()
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.METADATA_GET);
    expect((request?.payload as MetadataGet | undefined)?.appId).toBe('app');

    // Server replies METADATA carrying the worker-assigned WIRE correlation; the worker maps it
    // back to the window's own correlation (99).
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.METADATA,
        subId: 0,
        correlation: request?.correlation ?? 0n,
        payload: create(MetadataSchema, {
          appId: 'app',
          version: '1',
          etag: 'e2',
          definition: '{}',
        }),
      })
    );
    const reply = posted.find(
      (m) => typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'metadata'
    );
    expect(reply).toMatchObject({
      kind: 'metadata',
      correlation: 99,
      version: '1',
      definition: '{}',
    });
  });

  it('fans a server METADATA_UPDATE push out to the window', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    socket().emit(
      serverFrame(
        2,
        MsgType.METADATA_UPDATE,
        0,
        create(MetadataUpdateSchema, { appId: 'dev-harness', version: '0.2.0', etag: 'W/"v2"' })
      )
    );

    const pushed = posted.find(
      (m) =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'metadataUpdate'
    );
    expect(pushed).toMatchObject({
      kind: 'metadataUpdate',
      appId: 'dev-harness',
      version: '0.2.0',
    });
  });

  it('forwards a wsRequest and routes the WS_RESULT reply back by correlation', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    send({
      type: 'wsRequest',
      correlation: 77,
      op: 'put',
      resource: 'workspace',
      id: 'default',
      name: 'Default',
      document: '{"windows":[]}',
    });
    const request = socket()
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.WS_PUT);
    expect((request?.payload as WsPut | undefined)?.id).toBe('default');
    expect((request?.payload as WsPut | undefined)?.document).toBe('{"windows":[]}');

    // Server replies WS_RESULT with the worker-assigned WIRE correlation; the worker maps it back
    // to the window's own correlation (77) and decodes the int64 fields to numbers.
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.WS_RESULT,
        subId: 0,
        correlation: request?.correlation ?? 0n,
        payload: create(WsResultSchema, {
          resource: 'workspace',
          entries: [
            {
              id: 'default',
              name: 'Default',
              document: '{"windows":[]}',
              revision: 3n,
              modifiedMs: 42n,
            },
          ],
        }),
      })
    );
    const reply = posted.find(
      (m) => typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'wsResult'
    );
    expect(reply).toMatchObject({
      kind: 'wsResult',
      correlation: 77,
      resource: 'workspace',
      entries: [{ id: 'default', revision: 3, modifiedMs: 42 }],
    });
  });

  /** Drive window A to a ready connection and issue one settings put; return the wire correlation to reply on. */
  function settingsPutFromA(a: ReturnType<typeof fakePort>, document: string): bigint {
    a.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    a.send({
      type: 'wsRequest',
      correlation: 5,
      op: 'put',
      resource: 'settings',
      id: 'global',
      name: '',
      document,
    });
    const request = socket()
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.WS_PUT);
    return request?.correlation ?? 0n;
  }

  it('fans a CONFIRMED settings put to the OTHER window, origin-excluded (#99)', () => {
    const { a, b } = bootTwoWindows();
    const wire = settingsPutFromA(a, '{"theme.color":"ocean"}');

    // Server confirms the write (echoes the stored entry). The other window learns of it live; the writer
    // does NOT (it already applied the value optimistically).
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.WS_RESULT,
        subId: 0,
        correlation: wire,
        payload: create(WsResultSchema, {
          resource: 'settings',
          entries: [
            {
              id: 'global',
              name: '',
              document: '{"theme.color":"ocean"}',
              revision: 1n,
              modifiedMs: 1n,
            },
          ],
        }),
      })
    );
    expect(resourceChanged(b.posted)).toMatchObject({
      resource: 'settings',
      id: 'global',
      document: '{"theme.color":"ocean"}',
    });
    expect(resourceChanged(a.posted)).toBeUndefined(); // origin-excluded
  });

  it('does NOT fan a REJECTED settings put (empty entries) to other windows (#99)', () => {
    const { a, b } = bootTwoWindows();
    const wire = settingsPutFromA(a, '{"theme.color":"ocean"}');

    // A rejected put resolves WS_RESULT with NO entries (server cap/over-size); the origin rolls back, so
    // no other window may adopt the rejected value.
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.WS_RESULT,
        subId: 0,
        correlation: wire,
        payload: create(WsResultSchema, { resource: 'settings', entries: [] }),
      })
    );
    expect(resourceChanged(b.posted)).toBeUndefined();
  });

  it('does NOT fan a non-syncable kind (workspace) even on a confirmed put (#99)', () => {
    const { a, b } = bootTwoWindows();
    a.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    a.send({
      type: 'wsRequest',
      correlation: 9,
      op: 'put',
      resource: 'workspace',
      id: 'default',
      name: 'Default',
      document: '{"windows":[]}',
    });
    const wire = socket()
      .sent.map((x) => decodeProto(x))
      .find((f) => f.type === MsgType.WS_PUT)?.correlation;
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.WS_RESULT,
        subId: 0,
        correlation: wire ?? 0n,
        payload: create(WsResultSchema, {
          resource: 'workspace',
          entries: [
            {
              id: 'default',
              name: 'Default',
              document: '{"windows":[]}',
              revision: 1n,
              modifiedMs: 1n,
            },
          ],
        }),
      })
    );
    expect(resourceChanged(b.posted)).toBeUndefined(); // workspace is not on SYNCABLE_RESOURCES
  });

  it('maps each WS op to its frame type with the right fields', () => {
    const { send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    const base = { correlation: 1, resource: 'workspace', name: '', document: '' };
    send({ ...base, type: 'wsRequest', op: 'get', id: 'ws-a' });
    send({ ...base, type: 'wsRequest', op: 'list', id: '' });
    send({ ...base, type: 'wsRequest', op: 'delete', id: 'ws-b' });

    const frames = socket().sent.map((b) => decodeProto(b));
    expect(frames.find((f) => f.type === MsgType.WS_GET)).toBeDefined();
    expect(frames.find((f) => f.type === MsgType.WS_LIST)).toBeDefined();
    const del = frames.find((f) => f.type === MsgType.WS_DELETE);
    expect((del?.payload as { id?: string } | undefined)?.id).toBe('ws-b');
  });

  /** Send a wsRequest of the given op and return its worker-assigned wire correlation. */
  function sendWsRequest(send: (r: PortRequest) => void, correlation: number, op: string): bigint {
    send({
      type: 'wsRequest',
      correlation,
      op,
      resource: 'theme',
      id: 'x',
      name: '',
      document: '',
    } as PortRequest);
    return (
      socket()
        .sent.map((b) => decodeProto(b))
        .find((f) => f.type === MsgType.WS_GET || f.type === MsgType.WS_LIST)?.correlation ?? 0n
    );
  }

  function wsError(posted: unknown[]): { correlation?: number; message?: string } | undefined {
    return posted.find(
      (m) => typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'wsError'
    ) as { correlation?: number; message?: string } | undefined;
  }

  it('routes a correlated ERROR to the pending WS request as a wsError, not a timeout (#96)', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    const wire = sendWsRequest(send, 88, 'list');
    // The server refuses with a correlated ERROR (the theme WS_LIST refuse). The worker used to ignore every
    // non-auth ERROR, leaking the request until timeout; it must now reject it by wire correlation.
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.ERROR,
        subId: 0,
        correlation: wire,
        payload: create(ErrorSchema, {
          code: ErrorCode.INTERNAL,
          message: 'theme storage unavailable',
        }),
      })
    );
    expect(wsError(posted)).toMatchObject({
      correlation: 88,
      message: 'theme storage unavailable',
    });
  });

  it('rejects the correlated WS request AND expires the session on an auth ERROR (#96)', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    const wire = sendWsRequest(send, 5, 'get');
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.ERROR,
        subId: 0,
        correlation: wire,
        payload: create(ErrorSchema, { code: ErrorCode.UNAUTHENTICATED, message: 'token expired' }),
      })
    );
    // Fail-fast the specific request AND expire the session (that order).
    expect(wsError(posted)).toMatchObject({ correlation: 5 });
    expect(authStates(posted).at(-1)).toBe('expired');
  });

  it('rejects an in-flight WS request when the socket drops (does not resume) (#96)', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    sendWsRequest(send, 9, 'list');
    socket().close();
    expect(wsError(posted)).toMatchObject({ correlation: 9, message: 'connection lost' });
  });

  it('fails an in-flight ACTION_PARAMS when the socket drops — same shape as the WS drain (#96)', () => {
    // ACTION_PARAMS_GET is one-shot, on control sub 0, and is NOT replayed on resume: the session
    // replays frames per subscription, and sub 0 is never one. Left alone the route sits until its
    // TTL and the window's promise until its own deadline, then reports a TIMEOUT — the wrong code
    // and the wrong latency for something that is simply not going to be answered.
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    send({
      type: 'actionParams',
      correlation: 91,
      action: 'view:p/v#a',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '',
      metadataEtag: '',
      deadlineMs: 8_000,
    });
    socket().close();
    expect(posted).toContainEqual({
      kind: 'actionParams',
      correlation: 91,
      outcome: 'error',
      defaults: {},
      options: {},
      code: 'ACTION_PARAMS_DISCONNECTED',
      message: 'connection lost',
    });
  });

  it('ignores a late duplicate terminal for a WS request — first (WS_RESULT) wins (#96)', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );

    const wire = sendWsRequest(send, 3, 'list');
    socket().emit(
      encodeProto({
        seq: 2n,
        type: MsgType.WS_RESULT,
        subId: 0,
        correlation: wire,
        payload: create(WsResultSchema, { resource: 'theme', entries: [] }),
      })
    );
    // A late ERROR for the same (already-settled, entry-deleted) correlation is a no-op — no second post.
    socket().emit(
      encodeProto({
        seq: 3n,
        type: MsgType.ERROR,
        subId: 0,
        correlation: wire,
        payload: create(ErrorSchema, { code: ErrorCode.INTERNAL, message: 'late' }),
      })
    );
    expect(posted.filter((m) => (m as { kind?: string }).kind === 'wsResult')).toHaveLength(1);
    expect(wsError(posted)).toBeUndefined();
  });

  it('drops a QUEUED WS request after its deadline so a late reconnect cannot send it (#96)', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open(); // HELLO sent, but NOT ready (no WELCOME yet) → a wsRequest QUEUES rather than sends
    const wsPut = (): boolean =>
      socket()
        .sent.map((b) => decodeProto(b))
        .some((f) => f.type === MsgType.WS_PUT);

    send({
      type: 'wsRequest',
      correlation: 12,
      op: 'put',
      resource: 'workspace',
      id: 'd',
      name: 'D',
      document: '{}',
    });
    expect(wsPut()).toBe(false); // queued, not sent

    // The caller's patience elapses before the reconnect handshake completes → the queued request is
    // dropped + rejected, instead of lingering to be flushed later.
    vi.advanceTimersByTime(15_000);
    expect(wsError(posted)).toMatchObject({ correlation: 12 });

    // A late WELCOME (the reconnect finally settles) must NOT flush the abandoned request — no mutation
    // after the caller already saw failure.
    socket().emit(
      serverFrame(2, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    expect(wsPut()).toBe(false);
  });

  it('re-checks the deadline in flushPending so a reconnect racing the timer cannot stale-send (#96)', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open(); // HELLO sent, not ready → the wsRequest QUEUES
    const wsPut = (): boolean =>
      socket()
        .sent.map((b) => decodeProto(b))
        .some((f) => f.type === MsgType.WS_PUT);

    send({
      type: 'wsRequest',
      correlation: 21,
      op: 'put',
      resource: 'workspace',
      id: 'd',
      name: 'D',
      document: '{}',
    });
    expect(wsPut()).toBe(false); // queued

    // Wall-clock passes the deadline WITHOUT the queue timer task running (a delayed timer, or a WELCOME
    // dispatched in the same tick the timer was due): the pending entry is still queued when the reconnect
    // settles. flushPending must re-check the absolute deadline and drop it rather than stale-send.
    vi.setSystemTime(15_001);
    socket().emit(
      serverFrame(2, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r-1' }))
    );
    expect(wsPut()).toBe(false); // dropped by the flushPending deadline re-check, not sent
    expect(wsError(posted)).toMatchObject({ correlation: 21 });
  });
});

describe('worker command transport', () => {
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

  const frameCorr = (
    seq: number,
    type: MsgType,
    correlation: bigint,
    payload: ReturnType<typeof create>
  ): Uint8Array => encodeProto({ seq: BigInt(seq), type, subId: 0, correlation, payload });

  const commandEvents = (posted: unknown[]): CommandMessage[] =>
    posted.filter(
      (m): m is CommandMessage =>
        typeof m === 'object' &&
        m !== null &&
        String((m as { kind?: string }).kind).startsWith('command')
    );

  function connectReady() {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', heartbeatMs: 5000 })
      )
    );
    return drivers;
  }

  it('sends COMMAND with typed params, routes ACK then RESULT, and frees the route', () => {
    const { posted, send } = connectReady();
    send({
      type: 'command',
      correlation: 42,
      commandId: 'cmd.ping',
      params: { qty: { t: 'int64', v: 5n }, px: { t: 'decimal', v: '1.50' } },
    });

    const cmd = lastFrame(socket().sent);
    expect(cmd.type).toBe(MsgType.COMMAND);
    const payload = cmd.payload as Command;
    expect(payload.commandId).toBe('cmd.ping');
    expect(payload.params.qty?.value.case).toBe('int64Value');
    expect(payload.params.qty?.value.value).toBe(5n);
    expect(payload.params.px?.value.case).toBe('decimalValue');
    const wire = cmd.correlation;

    socket().emit(
      frameCorr(2, MsgType.COMMAND_ACK, wire, create(CommandAckSchema, { serverTsMicros: 99n }))
    );
    socket().emit(
      frameCorr(
        3,
        MsgType.COMMAND_RESULT,
        wire,
        create(CommandResultSchema, {
          payload: {
            status: create(FieldValueSchema, { value: { case: 'stringValue', value: 'ok' } }),
          },
        })
      )
    );

    const events = commandEvents(posted);
    expect(events.map((e) => e.kind)).toEqual(['commandAck', 'commandResult']);
    expect(events[0]?.correlation).toBe(42);
    const result = events[1];
    expect(result?.kind === 'commandResult' && result.payload.status).toEqual({
      t: 'string',
      v: 'ok',
    });

    // Route freed on the terminal: a second terminal for the same wire is ignored.
    socket().emit(frameCorr(4, MsgType.COMMAND_RESULT, wire, create(CommandResultSchema, {})));
    expect(commandEvents(posted)).toHaveLength(2);
  });

  it('carries the bulk group id onto the COMMAND frame, blank when ungrouped (#67 slice 4)', () => {
    const { send } = connectReady();
    send({ type: 'command', correlation: 51, commandId: 'cmd.bulk', params: {}, groupId: 'grp-9' });
    expect((lastFrame(socket().sent).payload as Command).groupId).toBe('grp-9');

    send({ type: 'command', correlation: 52, commandId: 'cmd.ping', params: {} });
    expect((lastFrame(socket().sent).payload as Command).groupId).toBe('');
  });

  it('encodes a list command param and decodes a list command result (#67)', () => {
    const { posted, send } = connectReady();
    send({
      type: 'command',
      correlation: 7,
      commandId: 'cmd.bulk',
      params: {
        ids: {
          t: 'list',
          v: [
            { t: 'string', v: 'A' },
            { t: 'string', v: 'B' },
          ],
        },
      },
    });
    const cmd = lastFrame(socket().sent);
    const payload = cmd.payload as Command;
    const paramValue = payload.params.ids?.value;
    expect(paramValue?.case).toBe('listValue');
    const encodedIds =
      paramValue?.case === 'listValue'
        ? paramValue.value.values.map((v) =>
            v.value.case === 'stringValue' ? v.value.value : null
          )
        : [];
    expect(encodedIds).toEqual(['A', 'B']);
    const wire = cmd.correlation;

    socket().emit(frameCorr(2, MsgType.COMMAND_ACK, wire, create(CommandAckSchema, {})));
    socket().emit(
      frameCorr(
        3,
        MsgType.COMMAND_RESULT,
        wire,
        create(CommandResultSchema, {
          payload: {
            ids: create(FieldValueSchema, {
              value: {
                case: 'listValue',
                value: create(ListValueSchema, {
                  values: [
                    create(FieldValueSchema, { value: { case: 'stringValue', value: 'A' } }),
                    create(FieldValueSchema, { value: { case: 'stringValue', value: 'B' } }),
                  ],
                }),
              },
            }),
          },
        })
      )
    );
    const result = commandEvents(posted).find((e) => e.kind === 'commandResult');
    expect(result?.kind === 'commandResult' && result.payload.ids).toEqual({
      t: 'list',
      v: [
        { t: 'string', v: 'A' },
        { t: 'string', v: 'B' },
      ],
    });
  });

  it('routes a REJECT with field errors without a preceding ACK', () => {
    const { posted, send } = connectReady();
    send({ type: 'command', correlation: 7, commandId: 'cmd.req', params: {} });
    const wire = lastFrame(socket().sent).correlation;
    socket().emit(
      frameCorr(
        2,
        MsgType.COMMAND_REJECT,
        wire,
        create(CommandRejectSchema, {
          code: 'VALIDATION',
          message: 'bad',
          fieldErrors: [{ field: 'amount', message: 'required' }],
        })
      )
    );
    const reject = commandEvents(posted)[0];
    expect(reject?.kind).toBe('commandReject');
    expect(reject?.kind === 'commandReject' && reject.code).toBe('VALIDATION');
    expect(reject?.kind === 'commandReject' && reject.fieldErrors[0]?.field).toBe('amount');
  });

  it.each([
    ['a raw bound bool', true],
    ['null', null],
    ['a list with a raw element', { t: 'list', v: [{ t: 'int64', v: 1n }, 2] }],
  ])(
    'REJECTS a param that is not a CommandValue (%s) at once, sending nothing (#321)',
    (_, bad) => {
      // It used to throw after the route was registered: no frame, no reply, and the tracker waited
      // out its client deadline to report "unknown" for a command that was never sent.
      const { posted, send } = connectReady();
      const framesBefore = socket().sent.length;
      send({
        type: 'command',
        correlation: 77,
        commandId: 'cmd.setActive',
        params: { orderId: { t: 'string', v: 'o1' }, active: bad as never },
      });
      expect(socket().sent.length).toBe(framesBefore);
      expect(commandEvents(posted)).toEqual([
        {
          kind: 'commandReject',
          correlation: 77,
          code: 'CLIENT_UNENCODABLE',
          message: 'The command could not be sent.',
          fieldErrors: [{ field: 'active', message: 'is not a value this command can carry' }],
        },
      ]);
      // The worker is still usable: the next well-formed command goes out, on the FIRST wire
      // correlation, so the refused one took no sequence number and registered no route.
      send({ type: 'command', correlation: 78, commandId: 'cmd.ping', params: {} });
      expect(lastFrame(socket().sent).type).toBe(MsgType.COMMAND);
      expect(lastFrame(socket().sent).correlation).toBe(1n);
    }
  );

  it('routes a server TIMEOUT terminal', () => {
    const { posted, send } = connectReady();
    send({ type: 'command', correlation: 8, commandId: 'cmd.ping', params: {} });
    const wire = lastFrame(socket().sent).correlation;
    socket().emit(
      frameCorr(
        2,
        MsgType.COMMAND_TIMEOUT,
        wire,
        create(CommandTimeoutSchema, { timeoutMs: 2000n })
      )
    );
    expect(commandEvents(posted)[0]?.kind).toBe('commandTimeout');
  });

  it('reports unknown-outcome when the socket drops mid-flight, and never resends', () => {
    const { posted, send } = connectReady();
    send({ type: 'command', correlation: 9, commandId: 'cmd.ping', params: {} });
    socket().close();
    expect(
      commandEvents(posted).some((e) => e.kind === 'commandDisconnected' && e.correlation === 9)
    ).toBe(true);
  });

  it('release drops the route so a late server reply is ignored', () => {
    const { posted, send } = connectReady();
    send({ type: 'command', correlation: 11, commandId: 'cmd.ping', params: {} });
    const wire = lastFrame(socket().sent).correlation;
    send({ type: 'commandRelease', correlation: 11 });
    socket().emit(frameCorr(2, MsgType.COMMAND_RESULT, wire, create(CommandResultSchema, {})));
    expect(commandEvents(posted)).toHaveLength(0);
  });

  it('reports unknown-outcome immediately when not connected (never queues a command)', () => {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    // not opened / no WELCOME ⇒ not ready
    drivers.send({ type: 'command', correlation: 3, commandId: 'cmd.ping', params: {} });
    expect(commandEvents(drivers.posted)).toEqual([
      { kind: 'commandDisconnected', correlation: 3 },
    ]);
    expect(
      FakeWebSocket.instances[0]?.sent.some((b) => decodeProto(b).type === MsgType.COMMAND)
    ).toBeFalsy();
  });
});

describe('worker notification routing', () => {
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

  const notifications = (posted: unknown[]): NotificationMessage[] =>
    posted.filter(
      (m): m is NotificationMessage =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'notification'
    );

  it('decodes a NOTIFICATION and fans it to every window', () => {
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { allowedWsOrigins: ['ws://x'] });
    const a = fakePort();
    const b = fakePort();
    scope.onconnect?.({ ports: [a.port] });
    scope.onconnect?.({ ports: [b.port] });
    a.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', heartbeatMs: 5000 })
      )
    );

    socket().emit(
      serverFrame(
        2,
        MsgType.NOTIFICATION,
        0,
        create(NotificationSchema, {
          id: 'n-1',
          severity: Severity.WARNING,
          title: 'Order filled',
          body: 'O-1',
          eventClass: 'notification.fill',
          actions: [{ type: 'open-view', label: 'Blotter', target: 'view.blotter' }],
          tsMicros: 1_718_000_000_000_000n,
        })
      )
    );

    for (const window of [a, b]) {
      const got = notifications(window.posted);
      expect(got).toHaveLength(1);
      expect(got[0]).toMatchObject({
        kind: 'notification',
        id: 'n-1',
        severity: 'warning',
        title: 'Order filled',
        eventClass: 'notification.fill',
        ts: 1_718_000_000_000,
      });
      expect(got[0]?.actions[0]).toEqual({
        type: 'open-view',
        label: 'Blotter',
        target: 'view.blotter',
      });
    }
  });

  it('maps an unspecified severity to info', () => {
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { allowedWsOrigins: ['ws://x'] });
    const a = fakePort();
    scope.onconnect?.({ ports: [a.port] });
    a.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's', heartbeatMs: 5000 })
      )
    );
    socket().emit(
      serverFrame(2, MsgType.NOTIFICATION, 0, create(NotificationSchema, { id: 'n-2', title: 'x' }))
    );
    expect(notifications(a.posted)[0]?.severity).toBe('info');
  });
});

describe('worker notification recovery (#51)', () => {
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

  const notifications = (posted: unknown[]): NotificationMessage[] =>
    posted.filter(
      (m): m is NotificationMessage =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'notification'
    );

  /** The decoded NOTIFICATIONS_GET frames the worker sent, in order. */
  const healRequests = (ws: FakeWebSocket) =>
    ws.sent.map((b) => decodeProto(b)).filter((f) => f.type === MsgType.NOTIFICATIONS_GET);

  const bootConnected = (capabilities: string[]) => {
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { allowedWsOrigins: ['ws://x'] });
    const a = fakePort();
    scope.onconnect?.({ ports: [a.port] });
    a.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', heartbeatMs: 5000, capabilities })
      )
    );
    return { scope, a };
  };

  const wireNotification = (id: string, tsMicros: bigint) =>
    create(NotificationSchema, { id, severity: Severity.INFO, title: id, tsMicros });

  /** Emit the server's NOTIFICATIONS reply echoing the worker's pending heal correlation. */
  const emitHealReply = (ids: [string, bigint][], correlationOverride?: bigint) => {
    const pending = healRequests(socket()).at(-1);
    const correlation = correlationOverride ?? pending?.correlation ?? 0n;
    socket().emit(
      encodeProto({
        seq: 50n,
        type: MsgType.NOTIFICATIONS,
        subId: 0,
        correlation,
        payload: create(NotificationsSchema, {
          notifications: ids.map(([id, ts]) => wireNotification(id, ts)),
        }),
      })
    );
  };

  it('heals on WELCOME when the server advertises notification-recovery', () => {
    bootConnected(['notification-recovery']);
    const requests = healRequests(socket());
    expect(requests).toHaveLength(1);
    expect(requests[0]?.correlation).toBeGreaterThan(0n);
  });

  it('never sends NOTIFICATIONS_GET without the capability (fail closed)', () => {
    bootConnected(['locate', 'range']);
    expect(healRequests(socket())).toHaveLength(0);
  });

  it('heals again on NOTIFICATION_GAP', () => {
    bootConnected(['notification-recovery']);
    socket().emit(
      serverFrame(2, MsgType.NOTIFICATION_GAP, 0, create(NotificationGapSchema, { dropped: 3n }))
    );
    expect(healRequests(socket())).toHaveLength(2); // WELCOME heal + gap heal
  });

  it('fans the heal reply backfill-flagged and ignores a stale correlation', () => {
    const { a } = bootConnected(['notification-recovery']);
    emitHealReply([['n-old', 1_000_000n]]);
    const got = notifications(a.posted);
    expect(got).toHaveLength(1);
    expect(got[0]).toMatchObject({ id: 'n-old', backfill: true, ts: 1_000 });

    emitHealReply([['n-stale', 2_000_000n]], 999n); // no pending GET with this correlation
    expect(notifications(a.posted)).toHaveLength(1);
  });

  it('replays the session backlog (live + healed, ts-ordered, deduped) to a late window', () => {
    const { scope, a } = bootConnected(['notification-recovery']);
    socket().emit(serverFrame(2, MsgType.NOTIFICATION, 0, wireNotification('n-live', 5_000_000n)));
    emitHealReply([
      ['n-heal', 1_000_000n],
      ['n-live', 5_000_000n], // overlaps live delivery: deduped, not doubled
    ]);

    const late = fakePort();
    scope.onconnect?.({ ports: [late.port] });
    const replayed = notifications(late.posted);
    expect(replayed.map((m) => m.id)).toEqual(['n-heal', 'n-live']); // ts-ascending, deduped
    expect(replayed.every((m) => m.backfill === true)).toBe(true);

    // The original window saw the live one unflagged and the healed one flagged, no duplicate.
    const first = notifications(a.posted);
    expect(first.map((m) => [m.id, m.backfill ?? false])).toEqual([
      ['n-live', false],
      ['n-heal', true],
    ]);
  });

  it('logout clears the backlog — a later window never sees the previous user notifications', () => {
    const { scope, a } = bootConnected(['notification-recovery']);
    socket().emit(
      serverFrame(2, MsgType.NOTIFICATION, 0, wireNotification('n-private', 1_000_000n))
    );
    expect(notifications(a.posted)).toHaveLength(1);

    a.send({ type: 'logout' });
    const late = fakePort();
    scope.onconnect?.({ ports: [late.port] });
    expect(notifications(late.posted)).toHaveLength(0); // session history gone with the session
  });

  it('clears the backlog when a reconnect yields a FRESH session', async () => {
    const { scope, a } = bootConnected(['notification-recovery']);
    socket().emit(
      serverFrame(2, MsgType.NOTIFICATION, 0, wireNotification('n-old-session', 1_000_000n))
    );
    socket().close();
    await vi.advanceTimersByTimeAsync(1_000);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, {
          sessionId: 's-2', // fresh session: resume not honoured
          heartbeatMs: 5000,
          capabilities: ['notification-recovery'],
        })
      )
    );

    const late = fakePort();
    scope.onconnect?.({ ports: [late.port] });
    expect(notifications(late.posted)).toHaveLength(0); // old session's backlog is gone
    expect(healRequests(socket(1))).toHaveLength(1); // and the fresh session healed itself
    expect(notifications(a.posted).map((m) => m.id)).toEqual(['n-old-session']); // pre-drop history kept in-window
  });
});

function rejectsFor(posted: unknown[], subId: number) {
  return posted.filter(
    (m): m is { kind: 'reject'; subId: number; code: number; terminal: boolean; stale: boolean } =>
      typeof m === 'object' &&
      m !== null &&
      (m as { kind?: string }).kind === 'reject' &&
      (m as { subId?: number }).subId === subId
  );
}

describe('worker user filter (transport)', () => {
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

  const FILTER = '{"all":[{"col":"price","op":"gte","values":["100"]}]}';
  const FILTER2 = '{"all":[{"col":"symbol","op":"contains","values":["AAP"]}]}';

  function connectDev() {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );
    return drivers;
  }

  it('SUBSCRIBE carries the filter', () => {
    const d = connectDev();
    d.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices', filter: FILTER } });
    expect((lastFrame(socket().sent).payload as Subscribe).filter).toBe(FILTER);
  });

  it('a sort-only update preserves the filter; a filter-only update preserves the sort', () => {
    const d = connectDev();
    d.send({
      type: 'subscribe',
      subId: 7,
      spec: { tableRef: 'prices', sort: [{ column: 'symbol', dir: 'asc' }], filter: FILTER },
    });
    d.send({ type: 'subscribeUpdate', subId: 7, sort: [{ column: 'symbol', dir: 'desc' }] });
    let update = lastFrame(socket().sent).payload as SubscribeUpdate;
    expect(update.filter).toBe(FILTER); // a re-sort does not drop the filter
    expect(update.sort.map((s) => s.column)).toEqual(['symbol']);

    d.send({ type: 'subscribeUpdate', subId: 7, filter: FILTER2 });
    update = lastFrame(socket().sent).payload as SubscribeUpdate;
    expect(update.filter).toBe(FILTER2);
    expect(update.sort).toHaveLength(1); // a filter change does not drop the sort
  });

  it('a GAP re-subscribe restores the latest filter', async () => {
    const d = connectDev();
    d.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices', filter: FILTER } });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 1n }))
    );
    d.send({ type: 'subscribeUpdate', subId: 7, filter: FILTER2 }); // change the filter, then drop
    socket().close();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.GAP }] })
      )
    );
    const resub = socket(1)
      .sent.map((b) => decodeProto(b))
      .find((f) => f.type === MsgType.SUBSCRIBE);
    expect((resub?.payload as Subscribe | undefined)?.filter).toBe(FILTER2);
  });

  it('a reject before SUBSCRIBED is terminal; a reject after SUBSCRIBED is not', () => {
    const d = connectDev();
    // sub 7: rejected before it was ever confirmed → terminal.
    d.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices', filter: 'bad' } });
    socket().emit(
      serverFrame(
        5,
        MsgType.SUBSCRIBE_REJECT,
        7,
        create(SubscribeRejectSchema, { code: 4, message: 'invalid filter' })
      )
    );
    expect(rejectsFor(d.posted, 7).at(-1)?.terminal).toBe(true);

    // sub 8: confirmed, then a bad filter UPDATE is rejected → non-terminal (the stream stays live).
    d.send({ type: 'subscribe', subId: 8, spec: { tableRef: 'prices' } });
    socket().emit(
      serverFrame(6, MsgType.SUBSCRIBED, 8, create(SubscribedSchema, { totalRows: 1n }))
    );
    d.send({ type: 'subscribeUpdate', subId: 8, filter: 'bad' });
    socket().emit(
      serverFrame(
        7,
        MsgType.SUBSCRIBE_REJECT,
        8,
        create(SubscribeRejectSchema, { code: 4, message: 'invalid filter' })
      )
    );
    expect(rejectsFor(d.posted, 8).at(-1)?.terminal).toBe(false);
  });

  it('a STRUCTURAL reject (unauthorized) after SUBSCRIBED is terminal — the stream is gone', () => {
    const d = connectDev();
    d.send({ type: 'subscribe', subId: 9, spec: { tableRef: 'prices' } });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 9, create(SubscribedSchema, { totalRows: 1n }))
    );
    // code 1 = UNAUTHORIZED: entitlement narrowed under us — a teardown even though it was confirmed
    // (unlike a code-4 INVALID_FILTER update-reject, which keeps the live stream).
    socket().emit(
      serverFrame(
        6,
        MsgType.SUBSCRIBE_REJECT,
        9,
        create(SubscribeRejectSchema, { code: 1, message: 'no' })
      )
    );
    expect(rejectsFor(d.posted, 9).at(-1)?.terminal).toBe(true);
  });

  it('a STALE reject (code 6) after SUBSCRIBED is a structural teardown flagged stale (#45)', () => {
    const d = connectDev();
    d.send({ type: 'subscribe', subId: 10, spec: { tableRef: 'v' } });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 10, create(SubscribedSchema, { totalRows: 1n }))
    );
    // code 6 = STALE: the vtable's output schema changed under us — the stream is gone even though it was
    // confirmed, and `stale` marks it so the window remounts + re-subscribes rather than showing reject text.
    socket().emit(
      serverFrame(
        6,
        MsgType.SUBSCRIBE_REJECT,
        10,
        create(SubscribeRejectSchema, { code: 6, message: 'schema changed; re-subscribe to v' })
      )
    );
    const reject = rejectsFor(d.posted, 10).at(-1);
    expect(reject?.terminal).toBe(true);
    expect(reject?.stale).toBe(true);
  });

  it('a non-structural reject of a GAP re-subscribe (before the new SUBSCRIBED) is terminal', async () => {
    const d = connectDev();
    d.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    socket().emit(
      serverFrame(5, MsgType.SUBSCRIBED, 7, create(SubscribedSchema, { totalRows: 1n }))
    );
    socket().close();
    await vi.advanceTimersByTimeAsync(250);
    socket(1).open();
    // RESUMED with GAP → re-SUBSCRIBE; the stale confirmation is cleared, so the stream is unconfirmed
    // in the new session until a new SUBSCRIBED arrives.
    socket(1).emit(
      serverFrame(
        7,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.GAP }] })
      )
    );
    // The re-SUBSCRIBE is rejected with code 4 (a NON-structural code, so terminality turns purely on
    // confirmation) before any new SUBSCRIBED → terminal, not mistaken for an update-reject.
    socket(1).emit(
      serverFrame(
        8,
        MsgType.SUBSCRIBE_REJECT,
        7,
        create(SubscribeRejectSchema, { code: 4, message: 'no' })
      )
    );
    expect(rejectsFor(d.posted, 7).at(-1)?.terminal).toBe(true);
  });
});

describe('worker telemetry egress', () => {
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

  function connectDev() {
    const drivers = bootWorker({});
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );
    return drivers;
  }

  const framesOfType = (ws: FakeWebSocket, type: MsgType) =>
    ws.sent.map((b) => decodeProto(b)).filter((f) => f.type === type);

  it('batches actions accumulated within a flush window into ONE ACTION_LOG frame at ≤1 Hz', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'actionLog',
      events: [
        { tsMicros: 1000, windowId: 'w1', panelId: 'p1', action: 'panel.open', detail: '{}' },
        { tsMicros: 2000, windowId: 'w1', panelId: 'p2', action: 'panel.close', detail: '' },
      ],
    });
    drivers.send({
      type: 'actionLog',
      events: [{ tsMicros: 3000, windowId: 'w1', panelId: '', action: 'theme.select', detail: '' }],
    });
    // Nothing sent before the timer fires.
    expect(framesOfType(socket(), MsgType.ACTION_LOG)).toHaveLength(0);

    vi.advanceTimersByTime(1000);
    const frames = framesOfType(socket(), MsgType.ACTION_LOG);
    expect(frames).toHaveLength(1);
    const log = frames[0]?.payload as ActionLog;
    expect(log.events.map((e) => e.action)).toEqual(['panel.open', 'panel.close', 'theme.select']);
    expect(log.events[0]?.tsMicros).toBe(1000n);
    expect(log.events[0]?.windowId).toBe('w1');

    // A second window's worth of activity flushes on the NEXT tick (a fresh frame, not re-sent).
    vi.advanceTimersByTime(1000);
    expect(framesOfType(socket(), MsgType.ACTION_LOG)).toHaveLength(1);
  });

  it('batches metric samples into ONE CLIENT_METRICS frame per flush', () => {
    const drivers = connectDev();
    drivers.send({
      type: 'clientMetrics',
      samples: [{ name: 'client.long_frames', value: 3, tsMicros: 1000 }],
    });
    drivers.send({
      type: 'clientMetrics',
      samples: [{ name: 'client.panel_count', value: 4, tsMicros: 2000, tags: { origin: 'x' } }],
    });
    vi.advanceTimersByTime(1000);
    const frames = framesOfType(socket(), MsgType.CLIENT_METRICS);
    expect(frames).toHaveLength(1);
    const metrics = frames[0]?.payload as ClientMetrics;
    expect(metrics.samples.map((s) => s.name)).toEqual([
      'client.long_frames',
      'client.panel_count',
    ]);
    expect(metrics.samples[1]?.value).toBe(4);
    expect(metrics.samples[1]?.tags.origin).toBe('x');
  });

  it('reports panel-link fan-in as a DIMENSIONLESS client.link.sources sample', () => {
    // The wire name and the absence of tags are the whole contract, and until this test neither was
    // pinned anywhere: renaming the metric, or re-adding the `channel` tag ADR-0031 removed, left
    // every suite green while the server-side catalog entry silently stopped matching (the sample
    // would be dropped) or the cardinality became unbounded (a channel is named after a panel
    // INSTANCE now, so one tag value per open panel, forever).
    const drivers = connectDev();
    drivers.send({ type: 'linkJoin', panelId: 'sink', channel: 'panel:i-1' });
    drivers.send({ type: 'linkJoin', panelId: 'sink', channel: 'panel:i-2' });
    vi.advanceTimersByTime(1000);

    const samples = framesOfType(socket(), MsgType.CLIENT_METRICS)
      .flatMap((frame) => (frame.payload as ClientMetrics).samples)
      .filter((sample) => sample.name === 'client.link.sources');
    // One per join, counting the sources the SINK now follows — a distribution, not a gauge.
    expect(samples.map((sample) => sample.value)).toEqual([1, 2]);
    for (const sample of samples) {
      expect(sample.tags).toEqual({});
    }
  });

  it('buffers telemetry while disconnected and drains it on reconnect', () => {
    // Record BEFORE any connection exists (pre-login window): must not be dropped.
    const drivers = bootWorker({});
    drivers.send({
      type: 'actionLog',
      events: [{ tsMicros: 1, windowId: '', panelId: '', action: 'login.start', detail: '' }],
    });
    drivers.send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    // Socket open but no WELCOME yet ⇒ not OPEN-for-send until open(); flush holds.
    vi.advanceTimersByTime(2000);
    socket().open();
    socket().emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );
    vi.advanceTimersByTime(1000);
    const frames = framesOfType(socket(), MsgType.ACTION_LOG);
    expect(frames).toHaveLength(1);
    expect((frames[0]?.payload as ActionLog).events.map((e) => e.action)).toEqual(['login.start']);
  });

  it('drops the oldest entries past the ring cap (bounded, never unbounded)', () => {
    const drivers = connectDev();
    // Cap is 1000; push 1001 single-event batches so the very first is evicted.
    for (let i = 0; i < 1001; i += 1) {
      drivers.send({
        type: 'actionLog',
        events: [{ tsMicros: i, windowId: '', panelId: '', action: `a${String(i)}`, detail: '' }],
      });
    }
    vi.advanceTimersByTime(1000);
    const log = framesOfType(socket(), MsgType.ACTION_LOG)[0]?.payload as ActionLog;
    expect(log.events).toHaveLength(1000);
    expect(log.events[0]?.action).toBe('a1'); // a0 was dropped (oldest)
    expect(log.events.at(-1)?.action).toBe('a1000');
  });

  it('does not send an empty frame when there is nothing buffered', () => {
    connectDev();
    vi.advanceTimersByTime(3000);
    expect(framesOfType(socket(), MsgType.ACTION_LOG)).toHaveLength(0);
    expect(framesOfType(socket(), MsgType.CLIENT_METRICS)).toHaveLength(0);
  });
});

describe('panel linking (worker bus wiring, ADR-0031)', () => {
  /** Boot the worker and attach two independent window ports to the one shared link bus. */
  function bootTwoWindows() {
    FakeWebSocket.instances.length = 0; // isolate the "no socket opened" assertion from prior tests
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { oidc: OIDC, allowedWsOrigins: ['ws://x'] });
    const w1 = fakePort();
    const w2 = fakePort();
    scope.onconnect?.({ ports: [w1.port] });
    scope.onconnect?.({ ports: [w2.port] });
    return { w1, w2 };
  }
  const linkMsgs = (posted: unknown[]): LinkContextMessage[] =>
    posted.filter(
      (m): m is LinkContextMessage =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'linkContext'
    );
  const aapl = { type: 'fdc3.instrument', id: { ticker: 'AAPL' } } as const;

  it('leaveChannel drops ONE membership and keeps the rest (ADR-0031)', () => {
    // The worker's `linkLeave` dispatch is the only thing that reads the new optional `channel`, and
    // nothing else in the system would notice it being ignored: a colour switch re-joins the new
    // colour immediately afterwards, so it looks perfect by hand even with leaveChannel deleted.
    const { w1, w2 } = bootTwoWindows();
    w2.send({ type: 'linkJoin', panelId: 'sink', channel: 'red' });
    w2.send({ type: 'linkJoin', panelId: 'sink', channel: 'blue' });
    w2.posted.length = 0;

    w1.send({ type: 'linkLeave', panelId: 'sink', channel: 'red' });

    w1.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'src',
      context: { ...aapl },
      cause: 'user',
    });
    // (w1,'sink') is a DIFFERENT member from (w2,'sink') — w1 had nothing to leave, so this step
    // re-asserts the (windowId, panelId) keying rather than the dispatch branch.
    expect(linkMsgs(w2.posted)).toHaveLength(1);

    // ↓ This pair is what kills "ignore the channel and always leave everything": the sink's OWN
    // window leaves red, and blue must keep delivering.
    w2.send({ type: 'linkLeave', panelId: 'sink', channel: 'red' });
    w2.posted.length = 0;
    w1.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'src',
      context: { type: 'fdc3.instrument', id: { ticker: 'MSFT' } },
      cause: 'user',
    });
    expect(linkMsgs(w2.posted)).toHaveLength(0);

    w1.send({
      type: 'linkBroadcast',
      channel: 'blue',
      panelId: 'src',
      context: { type: 'fdc3.instrument', id: { ticker: 'IBM' } },
      cause: 'user',
    });
    expect(linkMsgs(w2.posted)).toHaveLength(1);
  });

  it('linkLeave with no channel drops EVERY membership (the panel is going away)', () => {
    const { w1, w2 } = bootTwoWindows();
    w2.send({ type: 'linkJoin', panelId: 'sink', channel: 'red' });
    w2.send({ type: 'linkJoin', panelId: 'sink', channel: 'blue' });

    w2.send({ type: 'linkLeave', panelId: 'sink' });
    w2.posted.length = 0;

    for (const channel of ['red', 'blue']) {
      w1.send({
        type: 'linkBroadcast',
        channel,
        panelId: 'src',
        context: { ...aapl },
        cause: 'user',
      });
    }
    expect(linkMsgs(w2.posted)).toHaveLength(0);
  });

  it('fans a broadcast out to a co-channel panel in another window — with no socket opened', () => {
    const { w1, w2 } = bootTwoWindows();
    w1.send({ type: 'linkJoin', panelId: 'A', channel: 'red' });
    w2.send({ type: 'linkJoin', panelId: 'B', channel: 'red' });
    w1.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'A',
      context: { ...aapl },
      cause: 'user',
    });

    const m2 = linkMsgs(w2.posted);
    expect(m2).toHaveLength(1);
    expect(m2[0]?.origin).toBe('A');
    expect(m2[0]?.context).toEqual(aapl);
    // Linking is client-only: handled before the connection gate, no 'start' sent, no WebSocket opened.
    expect(FakeWebSocket.instances).toHaveLength(0);
  });

  it('replays retained context to a window that joins after the broadcast', () => {
    const { w1, w2 } = bootTwoWindows();
    w1.send({ type: 'linkJoin', panelId: 'A', channel: 'red' });
    w1.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'A',
      context: { ...aapl },
      cause: 'user',
    });
    w2.send({ type: 'linkJoin', panelId: 'B', channel: 'red' });

    const m2 = linkMsgs(w2.posted);
    expect(m2).toHaveLength(1);
    expect(m2[0]?.target).toBe('B'); // targeted replay to the joiner
    expect(m2[0]?.context).toEqual(aapl);
  });

  // Issue #58: two windows opening the SAME panel id must be distinct members (keyed by the windowId the
  // worker binds at `start`), not a last-writer-wins collision. Pre-fix, w2's join evicted w1's 'A', so a
  // broadcast from either lost the other; keyed by (windowId, panelId) both coexist and both directions
  // deliver. (`start` under OIDC with no token opens no socket — linking runs before the connection gate.)
  it('keeps a same-panel-id panel in another window as a distinct member (both directions deliver)', () => {
    const { w1, w2 } = bootTwoWindows();
    w1.send({ type: 'start', url: 'ws://x', windowId: 'win-1' });
    w2.send({ type: 'start', url: 'ws://x', windowId: 'win-2' });
    w1.send({ type: 'linkJoin', panelId: 'A', channel: 'red' });
    w2.send({ type: 'linkJoin', panelId: 'A', channel: 'red' }); // SAME id, other window

    w2.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'A',
      context: { ...aapl },
      cause: 'user',
    });
    const m1 = linkMsgs(w1.posted);
    expect(m1).toHaveLength(1); // pre-fix: 0 (w1's 'A' had been evicted by w2's join)
    expect(m1[0]?.origin).toBe('A');
    expect(m1[0]?.originWindow).toBe('win-2'); // stamped from the broadcasting window's bound id
    expect(FakeWebSocket.instances).toHaveLength(0);
  });

  it('reaps a pre-`start` fallback member when the real `start` binds a different id (no orphan)', () => {
    const { w1, w2 } = bootTwoWindows();
    // A link op before `start` binds a synthetic fallback id and creates a member under it. (The product
    // client can't do this — it sends `start` in its constructor before exposing linkBus — but the worker
    // tolerates the ordering, so the rebind must not orphan the fallback-keyed member.)
    w1.send({ type: 'linkJoin', panelId: 'A', channel: 'red' });
    w1.send({ type: 'start', url: 'ws://x', windowId: 'win-1' }); // rebind → reap the fallback member
    w2.send({ type: 'start', url: 'ws://x', windowId: 'win-2' });
    w2.send({ type: 'linkJoin', panelId: 'B', channel: 'red' });
    w2.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'B',
      context: { ...aapl },
      cause: 'user',
    });

    // The orphaned pre-`start` 'A' member (fallback-keyed, still on red) would have received this had it
    // not been reaped on the real `start`. Reaped ⇒ w1's port gets nothing until it re-joins.
    expect(linkMsgs(w1.posted)).toHaveLength(0);
  });

  it('portClosing reaps the closing window’s link members so they stop fanning to a dead port', () => {
    const { w1, w2 } = bootTwoWindows();
    w1.send({ type: 'start', url: 'ws://x', windowId: 'win-1' });
    w2.send({ type: 'start', url: 'ws://x', windowId: 'win-2' });
    w1.send({ type: 'linkJoin', panelId: 'A', channel: 'red' });
    w2.send({ type: 'linkJoin', panelId: 'B', channel: 'red' });
    w2.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'B',
      context: { ...aapl },
      cause: 'user',
    });
    expect(linkMsgs(w1.posted)).toHaveLength(1); // w1 received the first broadcast

    w1.send({ type: 'portClosing' }); // w1's window unloads (its pagehide)
    w2.send({
      type: 'linkBroadcast',
      channel: 'red',
      panelId: 'B',
      context: { type: 'fdc3.instrument', id: { ticker: 'MSFT' } },
      cause: 'user',
    });
    expect(linkMsgs(w1.posted)).toHaveLength(1); // no new delivery — w1's member was reaped
  });
});

// The takeover seam (ADR-0005 fallback slice 2; connection.md §Host state seam + §Takeover
// re-attach): a successor leader seeds the incumbent's session and binds re-attached routes
// without disturbing CONTINUOUS streams; the incumbent publishes its state for that successor.
describe('worker takeover seam (seeding, reattach, state publication)', () => {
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

  const SEED = {
    sessionId: 's-prev',
    resumeToken: 'r-cached',
    lastSeqBySub: { '7': 42n },
    capabilities: ['locate'],
    heartbeatMs: 5000,
    authState: 'authenticated' as const,
  };

  function bootSeeded() {
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { initialState: SEED });
    const { port, posted, send } = fakePort();
    scope.onconnect?.({ ports: [port] });
    return { posted, send };
  }

  it('a seeded host resumes the incumbent session: HELLO carries the cached token + watermarks', () => {
    const { send } = bootSeeded();
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    const ws = socket();
    ws.open();

    const hello = lastFrame(ws.sent).payload as Hello;
    expect(hello.resume?.sessionToken).toBe('r-cached');
    expect(hello.resume?.lastSeq[7]).toBe(42n);
  });

  it('a re-attach APPLIED watermark newer than the cached one wins the HELLO ack (Codex !280)', () => {
    const { send } = bootSeeded(); // cached watermark for sub 7 is 42
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    // The window applied up to 45 before the old leader died (the cache lags by ≤ one tick) —
    // and another window's stale 40 must NOT regress the merged value.
    send({
      type: 'subscribe',
      subId: 7,
      spec: { tableRef: 'prices' },
      reattach: true,
      lastSeq: 45n,
    });
    send({
      type: 'subscribe',
      subId: 8,
      spec: { tableRef: 'orders' },
      reattach: true,
      lastSeq: 40n,
    });
    const ws = socket();
    ws.open();

    const hello = lastFrame(ws.sent).payload as Hello;
    expect(hello.resume?.lastSeq[7]).toBe(45n); // max(cached 42, applied 45)
    expect(hello.resume?.lastSeq[8]).toBe(40n); // unknown to the cache — the applied value
  });

  it('a reattach flushed inside the RESUMED window binds a CONTINUOUS sub with NO wire frame', () => {
    const { posted, send } = bootSeeded();
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    // The re-attach arrives BEFORE the handshake settles (the barrier flushed it): it queues.
    send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' }, reattach: true });
    const ws = socket();
    ws.open();
    ws.emit(
      serverFrame(
        1,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.CONTINUOUS }] })
      )
    );

    // Bind-only: no SUBSCRIBE went out, no resnapshot was signalled…
    expect(sentTypes(ws)).not.toContain(MsgType.SUBSCRIBE);
    expect(posted.some((m) => (m as { kind?: string }).kind === 'resnapshot')).toBe(false);
    // …and the continuous stream's replay routes to the re-attached window.
    ws.emit(serverFrame(43, MsgType.DELTA, 7, create(DeltaSchema, { upserts: [], totalRows: 5n })));
    expect(posted.some((m) => (m as { kind?: string }).kind === 'delta')).toBe(true);
  });

  it('a GAP-verdict reattach re-subscribes with the resnapshot flow', () => {
    const { posted, send } = bootSeeded();
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' }, reattach: true });
    const ws = socket();
    ws.open();
    ws.emit(
      serverFrame(
        1,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.GAP }] })
      )
    );

    expect(sentTypes(ws)).toContain(MsgType.SUBSCRIBE);
    expect(posted.some((m) => (m as { kind?: string }).kind === 'resnapshot')).toBe(true);
  });

  it('a LATE reattach (after the RESUMED flush) re-snapshots even though the verdict was CONTINUOUS', () => {
    const { posted, send } = bootSeeded();
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    const ws = socket();
    ws.open();
    ws.emit(
      serverFrame(
        1,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, { subs: [{ subId: 7, verdict: ResumeVerdict.CONTINUOUS }] })
      )
    );

    // The re-attach missed the flush window — its replay already passed. Fail-safe: re-snapshot.
    send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' }, reattach: true });
    expect(sentTypes(ws)).toContain(MsgType.SUBSCRIBE);
    expect(posted.some((m) => (m as { kind?: string }).kind === 'resnapshot')).toBe(true);
  });

  it('publishes the host state on WELCOME and refreshes watermarks on the periodic tick', () => {
    const snapshots: { resumeToken?: string; lastSeqBySub: Record<string, bigint> }[] = [];
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, {
      onStateChange: (s) =>
        snapshots.push({ resumeToken: s.resumeToken, lastSeqBySub: s.lastSeqBySub }),
    });
    const { port, send: sendReq } = fakePort();
    scope.onconnect?.({ ports: [port] });
    sendReq({ type: 'start', url: 'ws://x/swp', devToken: 'dev-1' });
    const ws = socket();
    ws.open();
    ws.emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1' })
      )
    );
    expect(snapshots.at(-1)?.resumeToken).toBe('r-1');

    sendReq({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    ws.emit(serverFrame(9, MsgType.DELTA, 7, create(DeltaSchema, { upserts: [], totalRows: 1n })));
    vi.advanceTimersByTime(5_000); // the watermark tick
    expect(snapshots.at(-1)?.lastSeqBySub['7']).toBe(9n);
  });
});

// Point-to-point window routing (layout-manager.md §Cross-window move v1): windowSend routes by
// the reverse windowId→port index with first-claim-wins identity (Codex design gate).
describe('worker window routing (windowSend / first-claim-wins)', () => {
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

  function windowMessages(posted: unknown[]): { fromWindowId: string; payload: unknown }[] {
    return posted.filter(
      (m): m is { kind: 'windowMessage'; fromWindowId: string; payload: unknown } =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'windowMessage'
    );
  }

  it('routes a windowSend to its target only, stamped with the sender identity', () => {
    const { a, b } = bootTwoWindows();
    a.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' });
    b.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-b' });

    a.send({ type: 'windowSend', targetWindowId: 'win-b', payload: { hello: 1 } });
    expect(windowMessages(b.posted)).toEqual([
      { kind: 'windowMessage', fromWindowId: 'win-a', payload: { hello: 1 } },
    ]);
    expect(windowMessages(a.posted)).toEqual([]); // not fanned, not echoed

    // An unknown target is a silent drop (the sender's own timeout is the failure signal).
    a.send({ type: 'windowSend', targetWindowId: 'nobody', payload: { hello: 2 } });
    expect(windowMessages(b.posted)).toHaveLength(1);
  });

  it('windowBroadcast fans to every OTHER window, never echoes the sender', () => {
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { oidc: undefined, allowedWsOrigins: ['ws://x'] });
    const a = fakePort();
    const b = fakePort();
    const c = fakePort();
    for (const w of [a, b, c]) {
      scope.onconnect?.({ ports: [w.port] });
    }
    a.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' });
    b.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-b' });
    c.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-c' });

    a.send({ type: 'windowBroadcast', payload: { reg: 1 } });
    expect(windowMessages(b.posted)).toEqual([
      { kind: 'windowMessage', fromWindowId: 'win-a', payload: { reg: 1 } },
    ]);
    expect(windowMessages(c.posted)).toEqual([
      { kind: 'windowMessage', fromWindowId: 'win-a', payload: { reg: 1 } },
    ]);
    expect(windowMessages(a.posted)).toEqual([]); // no self-echo
  });

  it('first-claim-wins: a duplicate live windowId cannot intercept; the claimant keeps routing', () => {
    const { a, b } = bootTwoWindows();
    a.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' });
    b.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' }); // hostile/duplicate claim

    // Traffic addressed to win-a reaches the FIRST claimant only.
    b.send({ type: 'windowSend', targetWindowId: 'win-a', payload: { probe: 1 } });
    expect(windowMessages(a.posted)).toHaveLength(1);
    // The rejected claimant is bound to a REAL synthetic id (not unbound): its sends are stamped
    // with that synthetic identity, never the contested one.
    expect(windowMessages(a.posted)[0]?.fromWindowId).toMatch(/^w-fallback-/);
  });

  it('a detach frees the routable id for a successor window', () => {
    const scope: HostScope = { onconnect: null };
    runConnectionWorker(scope, { oidc: undefined, allowedWsOrigins: ['ws://x'] });
    const a = fakePort();
    const b = fakePort();
    scope.onconnect?.({ ports: [a.port] });
    scope.onconnect?.({ ports: [b.port] });
    a.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' });
    b.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-b' });
    a.send({ type: 'portClosing' }); // full detach frees 'win-a'

    // While unclaimed, traffic to the freed id drops…
    b.send({ type: 'windowSend', targetWindowId: 'win-a', payload: { probe: 1 } });
    expect(windowMessages(a.posted)).toHaveLength(0);

    // …and a SUCCESSOR window can genuinely claim it: routing reaches the new port, not the old.
    const c = fakePort();
    scope.onconnect?.({ ports: [c.port] });
    c.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' });
    b.send({ type: 'windowSend', targetWindowId: 'win-a', payload: { probe: 2 } });
    expect(windowMessages(c.posted)).toEqual([
      { kind: 'windowMessage', fromWindowId: 'win-b', payload: { probe: 2 } },
    ]);
    expect(windowMessages(a.posted)).toHaveLength(0); // the detached original got nothing
  });

  it('confirms the EFFECTIVE bound identity to the window (windowBound; Codex !283)', () => {
    const { a, b } = bootTwoWindows();
    a.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' });
    b.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-a' }); // rejected duplicate claim

    const boundOf = (posted: unknown[]): string[] =>
      posted
        .filter(
          (m): m is { kind: 'windowBound'; windowId: string } =>
            typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'windowBound'
        )
        .map((m) => m.windowId);
    expect(boundOf(a.posted)).toEqual(['win-a']); // the claimant keeps its requested id
    expect(boundOf(b.posted)[0]).toMatch(/^w-fallback-/); // the loser learns its synthetic id
  });
});

// The full-detach path (connection.md §Worker lifecycle + §Follower liveness, ADR-0005 fallback):
// portClosing must free EVERYTHING the window owned, not just its link members — the server must
// stop paying for a dead window's streams, and status fan-out must stop reaching its port.
describe('worker port detach (portClosing full cleanup)', () => {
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

  /** Boot dev-mode, connect, and open one confirmed subscription per window. */
  function connectTwoWindows() {
    const { a, b } = bootTwoWindows();
    a.send({ type: 'start', url: 'ws://x/swp', windowId: 'win-1' });
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    a.send({ type: 'subscribe', subId: 7, spec: { tableRef: 'prices' } });
    b.send({ type: 'subscribe', subId: 8, spec: { tableRef: 'orders' } });
    return { a, b, ws };
  }

  it('UNSUBSCRIBEs the closing window’s streams (and only its streams)', () => {
    const { a, ws } = connectTwoWindows();
    a.send({ type: 'portClosing' });

    const unsubscribed = ws.sent
      .map((bytes) => decodeProto(bytes))
      .filter((f) => f.type === MsgType.UNSUBSCRIBE)
      .map((f) => f.subId);
    expect(unsubscribed).toEqual([7]); // w1's stream only — w2's sub 8 survives
  });

  it('a detached stream is forgotten: a resume-triggered re-subscribe sweep skips it', () => {
    const { a, ws } = connectTwoWindows();
    a.send({ type: 'portClosing' });

    // Kill the socket; reconnect lands on a FRESH session (WELCOME again) — the worker
    // re-subscribes everything it remembers. Sub 7 must not be remembered.
    ws.close();
    vi.advanceTimersByTime(250);
    const ws2 = socket(1);
    ws2.open();
    ws2.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-2' })));
    const resubscribed = ws2.sent
      .map((bytes) => decodeProto(bytes))
      .filter((f) => f.type === MsgType.SUBSCRIBE)
      .map((f) => f.subId);
    expect(resubscribed).toEqual([8]); // only the live window's stream came back
  });

  it('stops fanning status to a detached port', () => {
    const { a, ws } = connectTwoWindows();
    const before = a.posted.length;
    a.send({ type: 'portClosing' });

    ws.close(); // would broadcast 'disconnected' to every attached port
    expect(a.posted.length).toBe(before); // the detached port got nothing
  });

  it('detach is terminal: a post-portClosing request recreates nothing (Codex !279)', () => {
    const { a, ws } = connectTwoWindows();
    a.send({ type: 'portClosing' });
    const framesAfterDetach = ws.sent.length;

    // The raw port's handler is still installed — but the worker must ignore a detached port.
    a.send({ type: 'subscribe', subId: 9, spec: { tableRef: 'sneaky' } });
    expect(ws.sent.length).toBe(framesAfterDetach); // no SUBSCRIBE went out

    // And the ignored sub is not remembered: a fresh-session reconnect re-subscribes only w2's.
    ws.close();
    vi.advanceTimersByTime(250);
    const ws2 = socket(1);
    ws2.open();
    ws2.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-2' })));
    const resubscribed = ws2.sent
      .map((bytes) => decodeProto(bytes))
      .filter((f) => f.type === MsgType.SUBSCRIBE)
      .map((f) => f.subId);
    expect(resubscribed).toEqual([8]);
  });

  it('purges correlated reply routes on detach: a late reply is not delivered (Codex !279)', () => {
    const { a, ws } = connectTwoWindows();
    a.send({ type: 'metadataGet', correlation: 41, appId: '', etag: '' });
    a.send({ type: 'portClosing' });
    const before = a.posted.length;

    // The METADATA reply lands AFTER the detach — its route must be gone (in fallback mode the
    // port's outbound side is the bus, where a late reply could hit a recreated same-key window).
    // Reply on the worker-assigned wire correlation (the first metadataGet gets wire 1).
    ws.emit(
      encodeProto({
        seq: 2n,
        type: MsgType.METADATA,
        subId: 0,
        correlation: 1n,
        payload: create(MetadataSchema, {
          appId: 'app',
          version: '1',
          etag: 'e',
          definition: '{}',
        }),
      })
    );
    expect(a.posted.length).toBe(before);
  });
  it('portClosing drops the window’s ACTION_PARAMS routes, so a late reply reaches nobody', () => {
    // The route map is keyed by a worker-assigned wire correlation and holds a reference to the
    // window's port. Left behind, every detached window's in-flight request keeps that port alive
    // until the TTL — and a late reply posts to a port nobody is reading. Only the ROUTE is
    // observable from out here, through the reply that would otherwise arrive.
    const { a, b, ws } = connectTwoWindows();
    a.send({
      type: 'actionParams',
      correlation: 5,
      action: 'view:p/v#x',
      tableRef: 't',
      selectionKeys: [],
      metadataVersion: '',
      metadataEtag: '',
      deadlineMs: 8_000,
    });
    const frame = lastFrame(ws.sent);
    a.send({ type: 'portClosing' });
    a.posted.length = 0;
    b.posted.length = 0;
    ws.emit(
      serverFrame(9, MsgType.ACTION_PARAMS, 0, create(ActionParamsSchema, {}), frame.correlation)
    );
    expect(a.posted).toHaveLength(0);
    expect(b.posted.some((m) => (m as { kind?: string }).kind === 'actionParams')).toBe(false);
  });
});

// #319: a connection that cannot come up says why, and the socket is torn down on its first
// `error` or `close` (connection.md §Failure modes).
describe('connection failures (#319)', () => {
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

  const statuses = (
    posted: unknown[]
  ): Array<{ state: string; failure?: { kind: string; message: string } }> =>
    posted.filter(
      (m): m is { state: string; failure?: { kind: string; message: string } } =>
        typeof m === 'object' && m !== null && 'state' in m && !('kind' in m)
    );
  const lastStatus = (posted: unknown[]) => statuses(posted).at(-1);
  const metadataFailures = (posted: unknown[]) =>
    posted.filter(
      (m): m is { kind: 'metadataFailed'; correlation: number; message: string } =>
        typeof m === 'object' && m !== null && (m as { kind?: string }).kind === 'metadataFailed'
    );
  const refuse = (ws: FakeWebSocket, message: string): void => {
    ws.emit(
      serverFrame(
        1,
        MsgType.ERROR,
        0,
        create(ErrorSchema, { code: ErrorCode.UNSUPPORTED_VERSION, message })
      )
    );
    ws.closeFromServer('unsupported protocol version');
  };

  it('a refused protocol major is reported with both versions and fails the queued metadata request', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    send({ type: 'metadataGet', correlation: 7, appId: '', etag: '' });
    socket().open();
    refuse(socket(), 'unsupported protocol version 1.21: this server speaks protocol 2');

    const status = lastStatus(posted);
    expect(status?.state).toBe('disconnected');
    expect(status?.failure?.kind).toBe('refused');
    expect(status?.failure?.message).toContain(
      `this client's protocol version ${PROTOCOL_VERSION}`
    );
    expect(status?.failure?.message).toContain('this server speaks protocol 2');
    expect(metadataFailures(posted)).toEqual([
      { kind: 'metadataFailed', correlation: 7, message: status?.failure?.message },
    ]);
  });

  it('the close reason alone is recognised as a refusal when the ERROR cannot be read', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    send({ type: 'metadataGet', correlation: 8, appId: '', etag: '' });
    socket().open();
    socket().closeFromServer('unsupported protocol version');

    expect(lastStatus(posted)?.failure?.kind).toBe('refused');
    expect(metadataFailures(posted).map((m) => m.correlation)).toEqual([8]);
  });

  it('another pre-handshake close is not a refusal, and fails nothing', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    send({ type: 'metadataGet', correlation: 9, appId: '', etag: '' });
    socket().open();
    socket().closeFromServer('service unavailable');

    expect(lastStatus(posted)?.state).toBe('disconnected');
    expect(lastStatus(posted)?.failure).toBeUndefined();
    expect(metadataFailures(posted)).toEqual([]);
  });

  it('a socket that errors and never closes (a CSP block) is torn down, reported, and retried', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    send({ type: 'metadataGet', correlation: 10, appId: '', etag: '' });
    socket().failWithoutClose();

    const status = lastStatus(posted);
    expect(status?.state).toBe('disconnected');
    expect(status?.failure?.kind).toBe('unreachable');
    expect(status?.failure?.message).toContain('the socket to ws://x/swp never opened');
    expect(status?.failure?.message).toContain('connect-src');
    // Unreachable fails nothing early: the server may simply not be up yet.
    expect(metadataFailures(posted)).toEqual([]);

    // And it retries: before #319 the worker waited for a `close` that never came.
    vi.advanceTimersByTime(250);
    expect(FakeWebSocket.instances).toHaveLength(2);
    // The retry's `connecting` keeps the reason, so the next attempt does not erase it.
    expect(lastStatus(posted)).toMatchObject({
      state: 'connecting',
      failure: { kind: 'unreachable' },
    });
  });

  it('error then close tears down once', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    const before = statuses(posted).length;
    socket().failThenClose();

    expect(
      statuses(posted)
        .slice(before)
        .map((s) => s.state)
    ).toEqual(['disconnected']);
    vi.advanceTimersByTime(250);
    expect(FakeWebSocket.instances).toHaveLength(2);
    vi.advanceTimersByTime(10_000);
    expect(FakeWebSocket.instances).toHaveLength(2); // one reconnect, not two
  });

  it("a replaced socket's late event does not tear down its successor", () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(0).failWithoutClose();
    vi.advanceTimersByTime(250);
    socket(1).open();
    socket(1).emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r' })));
    expect(lastStatus(posted)?.state).toBe('connected');

    socket(0).onclose?.({ reason: '' }); // the first socket's belated close
    expect(lastStatus(posted)?.state).toBe('connected');
  });

  it('a constructor that throws is reported unreachable and retried', () => {
    let throws = true;
    class ThrowingWebSocket extends FakeWebSocket {
      constructor(url: string) {
        if (throws) {
          throw new DOMException('blocked', 'SecurityError');
        }
        super(url);
      }
    }
    vi.stubGlobal('WebSocket', ThrowingWebSocket);
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });

    expect(lastStatus(posted)?.failure?.kind).toBe('unreachable');
    expect(lastStatus(posted)?.failure?.message).toContain('(blocked)');
    throws = false;
    vi.advanceTimersByTime(250);
    expect(FakeWebSocket.instances).toHaveLength(1);
  });

  it('a WELCOME clears the failure', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(0).failWithoutClose();
    vi.advanceTimersByTime(250);
    socket(1).open();
    socket(1).emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r' })));
    expect(lastStatus(posted)?.failure).toBeUndefined();
    // and a later ordinary drop of the live session reports no failure
    socket(1).closeFromServer('');
    expect(lastStatus(posted)).toEqual({ state: 'disconnected' });
  });

  it('a metadata request made after the refusal waits for the next attempt', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(0).open();
    refuse(socket(0), 'unsupported protocol version 1.21: this server speaks protocol 2');

    // The refusal stands on the status, but this request did not wait for that attempt.
    send({ type: 'metadataGet', correlation: 11, appId: '', etag: '' });
    expect(metadataFailures(posted)).toEqual([]);

    // The next attempt succeeds (a server rolled back): the request is sent, not failed.
    vi.advanceTimersByTime(250);
    socket(1).open();
    socket(1).emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r' })));
    expect(metadataFailures(posted)).toEqual([]);
    expect(sentTypes(socket(1))).toContain(MsgType.METADATA_GET);
  });

  it('a RESUMED clears the failure', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(0).open();
    socket(0).emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r' })));
    socket(0).closeFromServer(''); // a live session drops
    vi.advanceTimersByTime(250);
    socket(1).open();
    refuse(socket(1), 'unsupported protocol version 1.21: this server speaks protocol 2');
    expect(lastStatus(posted)?.failure?.kind).toBe('refused');
    // The server is rolled back: the next attempt resumes the session.
    vi.advanceTimersByTime(500);
    socket(2).open();
    socket(2).emit(serverFrame(2, MsgType.RESUMED, 0, create(ResumedSchema, { subs: [] })));
    expect(lastStatus(posted)).toMatchObject({ state: 'connected', resumed: true });
    // A `connected` status never carries a failure, so the clear shows on the next ordinary drop:
    // an opened socket leaves a `refused` standing, so only the RESUMED can have cleared it.
    socket(2).closeFromServer('');
    expect(lastStatus(posted)).toEqual({ state: 'disconnected' });
  });

  it('an UNSUPPORTED_VERSION after the handshake is not a refusal', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket().open();
    socket().emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { resumeToken: 'r' })));
    socket().emit(
      serverFrame(2, MsgType.ERROR, 0, create(ErrorSchema, { code: ErrorCode.UNSUPPORTED_VERSION }))
    );
    socket().closeFromServer('');
    expect(lastStatus(posted)).toEqual({ state: 'disconnected' });
    expect(metadataFailures(posted)).toEqual([]);
  });

  it('a socket that opens disproves an earlier unreachable, but not an earlier refusal', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(0).failWithoutClose();
    vi.advanceTimersByTime(250);
    socket(1).open();
    socket(1).closeFromServer('service unavailable');
    expect(lastStatus(posted)?.failure).toBeUndefined();

    vi.advanceTimersByTime(500);
    socket(2).open();
    refuse(socket(2), 'unsupported protocol version 1.21: this server speaks protocol 2');
    vi.advanceTimersByTime(1_000);
    socket(3).open();
    socket(3).closeFromServer('service unavailable');
    expect(lastStatus(posted)?.failure?.kind).toBe('refused');
  });

  it('a still-connecting socket the worker closes itself (forceReconnect) is no failure', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    send({ type: 'forceReconnect' }); // the fake fires close at once; never opened
    expect(lastStatus(posted)).toEqual({ state: 'disconnected' });
    vi.advanceTimersByTime(250);
    expect(FakeWebSocket.instances).toHaveLength(2); // it still reconnects
  });

  it('a self-closed socket whose events arrive after a new start is no failure', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    const first = socket(0);
    first.close = (): void => {}; // a browser delivers close() events later, not synchronously
    send({ type: 'logout' });
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' }); // wantConnected re-armed
    first.failThenClose(); // the late events of the socket we closed
    expect(lastStatus(posted)?.failure).toBeUndefined();
  });

  it('logout clears the failure, and a socket closed by logout is not one', () => {
    const { posted, send } = bootWorker({});
    send({ type: 'start', url: 'ws://x/swp', devToken: 'dev' });
    socket(0).failWithoutClose();
    expect(lastStatus(posted)?.failure).toBeDefined();
    vi.advanceTimersByTime(250);
    send({ type: 'logout' });
    socket(1).failThenClose(); // closing a CONNECTING socket fires error + close in a browser
    expect(lastStatus(posted)).toEqual({ state: 'disconnected' });
  });
});
