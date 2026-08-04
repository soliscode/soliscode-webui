import { create } from '@bufbuild/protobuf';
import {
  decodeProto,
  encodeProto,
  MsgType,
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
    clientB.linkBus.broadcast('prices', { type: 'fdc3.instrument', id: { ticker: 'ACME' } });

    expect(seen).toEqual([{ type: 'fdc3.instrument', id: { ticker: 'ACME' } }]);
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
