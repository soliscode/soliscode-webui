import { create } from '@bufbuild/protobuf';
import {
  decodeProto,
  encodeProto,
  DeltaSchema,
  MsgType,
  ResumedSchema,
  ResumeVerdict,
  SubscribedSchema,
  WelcomeSchema,
  type Hello,
} from '@soliscode/protocol';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { createConnectionClient } from './client.js';
import {
  createFallbackConnection,
  EPOCH_STORAGE_KEY,
  type FallbackConnection,
} from './fallback.js';
import { type BusChannel, type EpochStore, type LockManagerLike } from './leader-election.js';

/** Minimal controllable fake WebSocket (mirrors worker-core.test.ts). */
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

  open(): void {
    this.readyState = FakeWebSocket.OPEN;
    this.onopen?.();
  }
  emit(bytes: Uint8Array): void {
    this.onmessage?.({ data: bytes.buffer as ArrayBuffer });
  }
}

function busHub() {
  const members: BusChannel[] = [];
  const make = (): BusChannel => {
    const channel: BusChannel = {
      onmessage: null,
      postMessage(data: unknown): void {
        for (const other of members) {
          if (other !== channel) {
            other.onmessage?.({ data });
          }
        }
      },
      close(): void {
        const index = members.indexOf(channel);
        if (index >= 0) {
          members.splice(index, 1);
        }
      },
    };
    members.push(channel);
    return channel;
  };
  return { make };
}

function fakeLockManager(): LockManagerLike {
  const waiting: Array<() => Promise<void>> = [];
  let busy = false;
  const pump = (): void => {
    if (busy) {
      return;
    }
    const next = waiting.shift();
    if (next === undefined) {
      return;
    }
    busy = true;
    void next().then(() => {
      busy = false;
      pump();
    });
  };
  return {
    request(_name, _options, callback): Promise<void> {
      waiting.push(callback);
      pump();
      return Promise.resolve();
    },
  };
}

function memoryEpochStore(): EpochStore {
  let value = 0;
  return {
    load: () => value,
    store: (epoch: number) => {
      value = epoch;
    },
  };
}

function serverFrame(
  seq: number,
  type: MsgType,
  subId: number,
  payload: ReturnType<typeof create>
) {
  return encodeProto({ seq: BigInt(seq), type, subId, correlation: 0n, payload });
}

function socket(index = 0): FakeWebSocket {
  const ws = FakeWebSocket.instances[index];
  if (!ws) {
    throw new Error(`no socket at index ${String(index)}`);
  }
  return ws;
}

describe('fallback connection (ADR-0005): windows share one session behind the client API', () => {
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

  function fallbackEnv() {
    const hub = busHub();
    const locks = fakeLockManager();
    const epochStore = memoryEpochStore();
    const noSchedule = (): (() => void) => () => undefined;
    const makeWindow = (busKey: string): FallbackConnection =>
      createFallbackConnection({
        workerOptions: {},
        busKey,
        locks,
        channel: hub.make(),
        epochStore,
        schedule: noSchedule,
      });
    return { makeWindow };
  }

  it('the first window leads and its client connects exactly as over a SharedWorker', () => {
    const { makeWindow } = fallbackEnv();
    const a = makeWindow('A');
    const statuses: string[] = [];
    const client = createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    client.onStatus((s) => statuses.push(s.state));

    expect(a.role()).toBe('leader');
    expect(FakeWebSocket.instances).toHaveLength(1);
    const ws = socket();
    ws.open();
    expect((decodeProto(ws.sent[0] ?? new Uint8Array()).payload as Hello).token).toBe('dev-1');
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    expect(statuses).toContain('connected');
  });

  it('a second window rides the leader’s session: one socket, follower traffic round-trips', () => {
    const { makeWindow } = fallbackEnv();
    const a = makeWindow('A');
    createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));

    const b = makeWindow('B');
    const clientB = createConnectionClient(b, { url: 'ws://x/swp', devToken: 'dev-1' });
    expect(b.role()).toBe('follower');
    expect(FakeWebSocket.instances).toHaveLength(1); // still ONE socket for both windows

    const infos: unknown[] = [];
    const channel = clientB.subscribe({ tableRef: 'prices' });
    channel.onSubscribed((info) => infos.push(info));

    const subscribe = ws.sent
      .map((bts) => decodeProto(bts))
      .find((f) => f.type === MsgType.SUBSCRIBE);
    expect(subscribe).toBeDefined();
    ws.emit(
      serverFrame(2, MsgType.SUBSCRIBED, channel.subId, create(SubscribedSchema, { totalRows: 3n }))
    );
    expect(infos).toEqual([{ schema: [], totalRows: 3 }]);
  });

  it('panel-link contexts fan across fallback windows (the same LinkBusCore serves the bus)', () => {
    const { makeWindow } = fallbackEnv();
    const a = makeWindow('A');
    const clientA = createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    const b = makeWindow('B');
    const clientB = createConnectionClient(b, { url: 'ws://x/swp', devToken: 'dev-1' });

    const seen: unknown[] = [];
    clientA.linkBus.join('watchlist', 'red');
    clientA.linkBus.onContext('watchlist', (context) => seen.push(context));
    clientB.linkBus.join('prices', 'red');
    clientB.linkBus.broadcast('prices', 'red', { type: 'fdc3.instrument', id: { ticker: 'ACME' } });

    expect(seen).toEqual([{ type: 'fdc3.instrument', id: { ticker: 'ACME' } }]);
  });

  it('a subscribe issued synchronously from the auth callback is not dropped (main.ts wiring)', () => {
    // The product shells subscribe from onAuth('authenticated'). Over the fallback's SYNCHRONOUS
    // direct port that reaction re-enters the host mid-`start` — the connection gate used to drop
    // it because wantConnected was armed only after the auth broadcast (caught by the e2e).
    const { makeWindow } = fallbackEnv();
    const a = makeWindow('A');
    const client = createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    const infos: unknown[] = [];
    client.onAuth((auth) => {
      if (auth.state === 'authenticated' && infos.length === 0) {
        infos.push('subscribed');
        client.subscribe({ tableRef: 'prices' }).onSubscribed((info) => infos.push(info));
      }
    });

    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    // The queued subscribe flushed on WELCOME and went to the wire.
    const subscribe = ws.sent
      .map((bts) => decodeProto(bts))
      .find((f) => f.type === MsgType.SUBSCRIBE);
    expect(subscribe).toBeDefined();
  });

  it('a follower stop() detaches it at the leader immediately (UNSUBSCRIBE, not TTL)', () => {
    // The client's own pagehide portClosing can land after the connection teardown closed the
    // channel (listener order), so the connection itself announces the close (Codex !282).
    const { makeWindow } = fallbackEnv();
    const a = makeWindow('A');
    createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));

    const b = makeWindow('B');
    const clientB = createConnectionClient(b, { url: 'ws://x/swp', devToken: 'dev-1' });
    const channel = clientB.subscribe({ tableRef: 'prices' });
    ws.emit(
      serverFrame(2, MsgType.SUBSCRIBED, channel.subId, create(SubscribedSchema, { totalRows: 1n }))
    );

    b.stop(); // the follower window goes away gracefully
    const unsubscribed = ws.sent
      .map((bts) => decodeProto(bts))
      .filter((f) => f.type === MsgType.UNSUBSCRIBE)
      .map((f) => f.subId);
    expect(unsubscribed).toEqual([channel.subId]); // detached NOW — no liveness TTL wait
  });

  it('stop() cancels the liveness schedule and closes the injected channel', () => {
    const hub = busHub();
    const channel = hub.make();
    let closed = false;
    const originalClose = channel.close.bind(channel);
    channel.close = (): void => {
      closed = true;
      originalClose();
    };
    let cancelled = 0;
    const connection = createFallbackConnection({
      workerOptions: {},
      busKey: 'A',
      locks: fakeLockManager(),
      channel,
      epochStore: memoryEpochStore(),
      schedule: () => () => {
        cancelled += 1;
      },
    });
    expect(connection.role()).toBe('leader');
    connection.stop();
    expect(closed).toBe(true);
    expect(cancelled).toBeGreaterThan(0);
    expect(connection.role()).toBe('idle');
  });

  it('solo mode (no primitives): the window runs a degenerate leader and works alone', () => {
    const solo = createFallbackConnection({
      workerOptions: {},
      busKey: 'S',
      epochStore: memoryEpochStore(),
      schedule: () => () => undefined,
    });
    const statuses: string[] = [];
    const client = createConnectionClient(solo, { url: 'ws://x/swp', devToken: 'dev-1' });
    client.onStatus((s) => statuses.push(s.state));

    expect(solo.role()).toBe('leader');
    const ws = socket();
    ws.open();
    ws.emit(serverFrame(1, MsgType.WELCOME, 0, create(WelcomeSchema, { sessionId: 's-1' })));
    expect(statuses).toContain('connected');
  });

  it('the default epoch store reads/writes localStorage, tolerating garbage and absence', () => {
    // Fake lock/channel (synchronous accession), DEFAULT epoch store — the unit under test.
    const boot = (busKey: string): FallbackConnection =>
      createFallbackConnection({
        workerOptions: {},
        busKey,
        locks: fakeLockManager(),
        channel: busHub().make(),
        schedule: () => () => undefined,
      });

    // No usable localStorage (this env): load() degrades to 0, store() must not throw.
    const bare = boot('A');
    expect(bare.role()).toBe('leader'); // storage-less accession: max(0, 0) + 1
    bare.stop();

    // A real-ish localStorage: the bumped epoch persists; garbage reads as 0.
    const stored = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      getItem: (key: string) => stored.get(key) ?? null,
      setItem: (key: string, value: string) => stored.set(key, value),
    });
    const first = boot('B');
    expect(first.role()).toBe('leader');
    expect(stored.get(EPOCH_STORAGE_KEY)).toBe('1');
    first.stop();

    stored.set(EPOCH_STORAGE_KEY, 'not-a-number');
    const second = boot('C');
    expect(second.role()).toBe('leader');
    expect(stored.get(EPOCH_STORAGE_KEY)).toBe('1'); // garbage → 0 → bumped to 1
    second.stop();
  });
});

// The ordered, loss-free takeover (ADR-0005 slice 2; connection.md §Takeover re-attach): a
// promoted follower collects every window's session replay behind the barrier, boots the host
// seeded with the incumbent's published snapshot, and only then reconnects — CONTINUOUS streams
// bind without a wire frame and their replay flows to the re-attached windows.
describe('fallback takeover (barrier + seeded resume)', () => {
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

  const flush = (): Promise<void> => Promise.resolve();

  function takeoverEnv() {
    const hub = busHub();
    const locks = fakeLockManager();
    const epochStore = memoryEpochStore();
    const barrierTasks: (() => void)[] = [];
    let nowMs = 0;
    const makeWindow = (busKey: string): FallbackConnection =>
      createFallbackConnection({
        workerOptions: {},
        busKey,
        locks,
        channel: hub.make(),
        epochStore,
        schedule: () => () => undefined,
        delay: (task) => {
          barrierTasks.push(task);
          return () => undefined;
        },
        now: () => nowMs,
      });
    return {
      makeWindow,
      fireBarrier: (): void => {
        barrierTasks.shift()?.();
      },
      advance: (ms: number): void => {
        nowMs += ms;
      },
    };
  }

  it('a leader death promotes a follower; sessions re-attach and resume the incumbent session', async () => {
    const env = takeoverEnv();
    const a = env.makeWindow('A');
    createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    const b = env.makeWindow('B');
    createConnectionClient(b, { url: 'ws://x/swp', devToken: 'dev-1' });
    const c = env.makeWindow('C');
    const clientC = createConnectionClient(c, { url: 'ws://x/swp', devToken: 'dev-1' });
    // D crashes silently before the takeover: it stays "recently alive" on the bus but will
    // never re-attach — the barrier must hold for it until the TIMEOUT, pinning the ordering
    // (the incumbent A, by contrast, is excluded from the expected set outright).
    const d = env.makeWindow('D');
    createConnectionClient(d, { url: 'ws://x/swp', devToken: 'dev-1' });
    d.stop();

    // The incumbent session: A leads, connects, publishes its state (r-1) to every follower.
    const ws0 = socket();
    ws0.open();
    ws0.emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );
    const channel = clientC.subscribe({ tableRef: 'prices' });
    const deltas: unknown[] = [];
    channel.onDelta((d) => deltas.push(d));
    ws0.emit(
      serverFrame(2, MsgType.SUBSCRIBED, channel.subId, create(SubscribedSchema, { totalRows: 1n }))
    );

    // The leader dies. B (next in the lock queue) accedes and collects re-attaches.
    a.stop();
    await flush();
    expect(b.role()).toBe('leader');
    // Loss-free ordering: NO new socket until the barrier ends — routes bind first.
    expect(FakeWebSocket.instances).toHaveLength(1);

    env.fireBarrier();
    expect(FakeWebSocket.instances).toHaveLength(2);
    const ws1 = socket(1);
    ws1.open();
    // The successor resumed the INCUMBENT session: the cached snapshot's token rode HELLO.
    const hello = decodeProto(ws1.sent[0] ?? new Uint8Array()).payload as Hello;
    expect(hello.resume?.sessionToken).toBe('r-1');

    // C's re-attach was collected behind the barrier: a CONTINUOUS verdict binds it with NO
    // wire frame, and the resumed stream's replay reaches C's client across the bus.
    ws1.emit(
      serverFrame(
        1,
        MsgType.RESUMED,
        0,
        create(ResumedSchema, {
          subs: [{ subId: channel.subId, verdict: ResumeVerdict.CONTINUOUS }],
        })
      )
    );
    const resubscribes = ws1.sent
      .map((bts) => decodeProto(bts))
      .filter((f) => f.type === MsgType.SUBSCRIBE);
    expect(resubscribes).toHaveLength(0);
    ws1.emit(
      serverFrame(
        9,
        MsgType.DELTA,
        channel.subId,
        create(DeltaSchema, { upserts: [], totalRows: 1n })
      )
    );
    expect(deltas).toHaveLength(1);
    expect(c.role()).toBe('follower');
  });

  it('the barrier ends early when every recently-alive window has re-attached', async () => {
    const env = takeoverEnv();
    const a = env.makeWindow('A');
    createConnectionClient(a, { url: 'ws://x/swp', devToken: 'dev-1' });
    const b = env.makeWindow('B');
    createConnectionClient(b, { url: 'ws://x/swp', devToken: 'dev-1' });
    const ws0 = socket();
    ws0.open();
    ws0.emit(
      serverFrame(
        1,
        MsgType.WELCOME,
        0,
        create(WelcomeSchema, { sessionId: 's-1', resumeToken: 'r-1', heartbeatMs: 5000 })
      )
    );

    // A's liveness signal goes stale before it dies: B then only waits for ITSELF, so its own
    // synchronous replay closes the barrier without any timer — the takeover is instant.
    env.advance(60_000);
    a.stop();
    await flush();
    expect(b.role()).toBe('leader');
    expect(FakeWebSocket.instances).toHaveLength(2); // no fireBarrier() needed
    socket(1).open(); // HELLO goes out on open — carrying the seeded resume token
    const hello = decodeProto(socket(1).sent[0] ?? new Uint8Array()).payload as Hello;
    expect(hello.resume?.sessionToken).toBe('r-1');
  });
});
