/**
 * Panel-linking bus parity on the leader-fallback path (#58 item 3; ADR-0016 + ADR-0005;
 * panel-linking.md §Testing, connection.md §Fallback details).
 *
 * The SharedWorker path's bus semantics are pinned by link-bus.test.ts (core), worker-core.test.ts
 * (wiring) and client.test.ts (window routing). This suite proves the SAME semantics hold when the
 * bus core runs in a leader-elected window with followers bridged over `swp-bus` — including
 * across a leader change, where members re-sync via the takeover session replay and per-type
 * retained context is deliberately lost (panel-linking.md §Failure modes: "Worker restart /
 * leader change: per-type retained context is lost; members re-sync").
 */
import { describe, expect, it, vi, beforeEach, afterEach } from 'vitest';

import { createConnectionClient, type ConnectionClient } from './client.js';
import { createFallbackConnection, type FallbackConnection } from './fallback.js';
import { type BusChannel, type EpochStore, type LockManagerLike } from './leader-election.js';
import type { Context } from './status.js';

/** Minimal fake WebSocket — the clients' dev-mode `start` opens sockets we never drive. */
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

const instrument = (ticker: string): Context => ({ type: 'fdc3.instrument', id: { ticker } });
const timeRange = (start: string): Context => ({ type: 'fdc3.timeRange', id: { start } });

describe('link-bus leader-fallback parity (#58 item 3)', () => {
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

  /** N fallback windows sharing one bus/lock/epoch env, each with a real client. */
  function windows(...keys: string[]) {
    const hub = busHub();
    const locks = fakeLockManager();
    const epochStore = memoryEpochStore();
    const barrierTasks: (() => void)[] = [];
    const made = new Map<string, { connection: FallbackConnection; client: ConnectionClient }>();
    for (const key of keys) {
      const connection = createFallbackConnection({
        workerOptions: {},
        busKey: key,
        locks,
        channel: hub.make(),
        epochStore,
        schedule: () => () => undefined,
        delay: (task) => {
          barrierTasks.push(task);
          return () => undefined;
        },
        now: () => 0,
      });
      const client = createConnectionClient(connection, { url: 'ws://x/swp', devToken: 'dev' });
      made.set(key, { connection, client });
    }
    const win = (key: string): { connection: FallbackConnection; client: ConnectionClient } => {
      const entry = made.get(key);
      if (!entry) {
        throw new Error(`no window ${key}`);
      }
      return entry;
    };
    return { win, fireBarrier: () => barrierTasks.shift()?.() };
  }

  it('broadcast fans to co-channel panels across windows, with origin exclusion (leader + followers)', () => {
    const { win } = windows('A', 'B', 'C');
    const seenA: Context[] = [];
    const seenB: Context[] = [];
    const seenC: Context[] = [];
    win('A').client.linkBus.join('watchlist', 'red');
    win('A').client.linkBus.onContext('watchlist', (c) => seenA.push(c));
    win('B').client.linkBus.join('blotter', 'red');
    win('B').client.linkBus.onContext('blotter', (c) => seenB.push(c));
    win('C').client.linkBus.join('chart', 'blue'); // other channel — must not receive
    win('C').client.linkBus.onContext('chart', (c) => seenC.push(c));

    win('B').client.linkBus.broadcast('blotter', instrument('AAPL'));

    expect(seenA).toEqual([instrument('AAPL')]); // leader window received a follower's broadcast
    expect(seenB).toEqual([]); // origin exclusion: no echo to the broadcasting panel
    expect(seenC).toEqual([]); // channel isolation
  });

  it('keeps two windows on the SAME panel id as distinct members (issue #58 keying)', () => {
    const { win } = windows('A', 'B');
    const seenA: Context[] = [];
    win('A').client.linkBus.join('P', 'red');
    win('A').client.linkBus.onContext('P', (c) => seenA.push(c));
    win('B').client.linkBus.join('P', 'red'); // SAME panel id, other window

    win('B').client.linkBus.broadcast('P', instrument('MSFT'));
    expect(seenA).toEqual([instrument('MSFT')]); // panelId-only keying would have evicted A's member
  });

  it('replays each retained TYPE to a late joiner in another window', () => {
    const { win } = windows('A', 'B');
    win('A').client.linkBus.join('watchlist', 'red');
    win('A').client.linkBus.broadcast('watchlist', instrument('AAPL'));
    win('A').client.linkBus.broadcast('watchlist', timeRange('2026-01-01'));

    const seen: Context[] = [];
    win('B').client.linkBus.onContext('late', (c) => seen.push(c));
    win('B').client.linkBus.join('late', 'red');

    expect(seen).toHaveLength(2); // one replay per retained type (instrument + timeRange coexist)
    expect(seen).toContainEqual(instrument('AAPL'));
    expect(seen).toContainEqual(timeRange('2026-01-01'));
  });

  it('de-dupes a context equal to the retained one (cross-window loop backstop)', () => {
    const { win } = windows('A', 'B');
    const seenA: Context[] = [];
    win('A').client.linkBus.join('watchlist', 'red');
    win('A').client.linkBus.onContext('watchlist', (c) => seenA.push(c));
    win('B').client.linkBus.join('blotter', 'red');

    win('B').client.linkBus.broadcast('blotter', instrument('AAPL'));
    win('B').client.linkBus.broadcast('blotter', instrument('AAPL')); // a reaction re-emits
    expect(seenA).toHaveLength(1); // no ping-pong across the bus
  });

  it('a closing follower window’s members are reaped over the bus (no fan to a dead window)', () => {
    const { win } = windows('A', 'B');
    const seenB: Context[] = [];
    win('A').client.linkBus.join('watchlist', 'red');
    win('B').client.linkBus.join('blotter', 'red');
    win('B').client.linkBus.onContext('blotter', (c) => seenB.push(c));

    // B's window unloads: the client's pagehide handler posts portClosing; simulate it directly
    // through the same stable port the client uses.
    win('B').connection.port.postMessage({ type: 'portClosing' });
    win('A').client.linkBus.broadcast('watchlist', instrument('AAPL'));
    expect(seenB).toEqual([]); // the reaped member no longer receives
  });

  it('membership re-syncs across a leader change; retained context is deliberately lost', async () => {
    const { win, fireBarrier } = windows('A', 'B', 'C');
    const seenB: Context[] = [];
    const seenC: Context[] = [];
    win('B').client.linkBus.join('watchlist', 'red');
    win('B').client.linkBus.onContext('watchlist', (c) => seenB.push(c));
    win('C').client.linkBus.join('prices', 'red');
    win('C').client.linkBus.onContext('prices', (c) => seenC.push(c));

    // Pre-takeover state: a broadcast retained on the (old) leader's bus core.
    win('C').client.linkBus.broadcast('prices', instrument('AAPL'));
    expect(seenB).toEqual([instrument('AAPL')]);

    // The leader dies; B takes over. The barrier collects B's and C's session replays (their
    // linkJoins re-sync membership); A never re-attaches, so the timeout ends the barrier.
    win('A').connection.stop();
    await flush();
    expect(win('B').connection.role()).toBe('leader');
    fireBarrier();

    // (a) Membership survived the leader change — both directions, still origin-excluded.
    win('C').client.linkBus.broadcast('prices', instrument('MSFT'));
    expect(seenB).toEqual([instrument('AAPL'), instrument('MSFT')]);
    expect(seenC).toEqual([]);
    win('B').client.linkBus.broadcast('watchlist', instrument('TSLA'));
    expect(seenC).toEqual([instrument('TSLA')]);
    expect(seenB).toEqual([instrument('AAPL'), instrument('MSFT')]); // no self-echo

    // (b) Per-type retention did NOT survive (spec'd: lost on leader change): a fresh joiner
    // gets no replay of the pre-takeover context, only of contexts broadcast since.
    const seenLate: Context[] = [];
    win('C').client.linkBus.onContext('late', (c) => seenLate.push(c));
    win('C').client.linkBus.join('late', 'red');
    expect(seenLate).toEqual([instrument('TSLA')]); // TSLA re-seeded retention; AAPL is gone
  });

  it('same-panel-id keying holds across a takeover (fresh windowId binding on the successor)', async () => {
    const { win, fireBarrier } = windows('A', 'B', 'C');
    const seenB: Context[] = [];
    win('B').client.linkBus.join('P', 'red');
    win('B').client.linkBus.onContext('P', (c) => seenB.push(c));
    win('C').client.linkBus.join('P', 'red'); // same panel id in another window

    win('A').connection.stop();
    await flush();
    fireBarrier();

    win('C').client.linkBus.broadcast('P', instrument('NVDA'));
    expect(seenB).toEqual([instrument('NVDA')]); // distinct (windowId, panelId) members re-synced
  });
});
