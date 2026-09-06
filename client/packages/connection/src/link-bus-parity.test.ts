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

/** Fire the pending takeover-barrier timeout, if one is armed. */
function fireBarrierIfPending(barrierTasks: (() => void)[]): void {
  barrierTasks.shift()?.();
}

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

    win('B').client.linkBus.broadcast('blotter', 'red', instrument('AAPL'));

    expect(seenA).toEqual([instrument('AAPL')]); // leader window received a follower's broadcast
    expect(seenB).toEqual([]); // origin exclusion: no echo to the broadcasting panel
    expect(seenC).toEqual([]); // channel isolation
  });

  it('leaves ONE channel over the leader host, keeping the others (ADR-0031)', () => {
    // This suite exists to prove the leader-elected host behaves identically to the SharedWorker.
    // Slice 2 added a leave VARIANT, so without a case here the parity claim would cover strictly
    // less of the surface than the surface has — and `leaveChannel` is the one branch whose failure
    // is invisible under the palette, since a colour switch re-joins immediately afterwards.
    // The sink lives in the FOLLOWER and the follower issues the leave, so the optional `channel`
    // crosses the one piece of this path that the leader host does not share with the SharedWorker:
    // the follower→leader `swp-bus` bridge. A leave issued by the leader would travel its own
    // in-memory port and prove only what worker-core.test.ts already pins.
    const { win } = windows('A', 'B');
    const seen: Context[] = [];
    win('B').client.linkBus.join('sink', 'red');
    win('B').client.linkBus.join('sink', 'blue');
    win('B').client.linkBus.onContext('sink', (c) => seen.push(c));
    win('A').client.linkBus.join('src', 'red');
    win('A').client.linkBus.join('src2', 'blue');

    win('B').client.linkBus.leave('sink', 'red');

    win('A').client.linkBus.broadcast('src', 'red', instrument('AAPL'));
    expect(seen).toEqual([]); // red is gone
    win('A').client.linkBus.broadcast('src2', 'blue', instrument('MSFT'));
    expect(seen).toEqual([instrument('MSFT')]); // blue survives the single-channel leave
  });

  it('keeps two windows on the SAME panel id as distinct members (issue #58 keying)', () => {
    const { win } = windows('A', 'B');
    const seenA: Context[] = [];
    win('A').client.linkBus.join('P', 'red');
    win('A').client.linkBus.onContext('P', (c) => seenA.push(c));
    win('B').client.linkBus.join('P', 'red'); // SAME panel id, other window

    win('B').client.linkBus.broadcast('P', 'red', instrument('MSFT'));
    expect(seenA).toEqual([instrument('MSFT')]); // panelId-only keying would have evicted A's member
  });

  it('replays each retained TYPE to a late joiner in another window', () => {
    const { win } = windows('A', 'B');
    win('A').client.linkBus.join('watchlist', 'red');
    win('A').client.linkBus.broadcast('watchlist', 'red', instrument('AAPL'));
    win('A').client.linkBus.broadcast('watchlist', 'red', timeRange('2026-01-01'));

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

    win('B').client.linkBus.broadcast('blotter', 'red', instrument('AAPL'));
    win('B').client.linkBus.broadcast('blotter', 'red', instrument('AAPL')); // a reaction re-emits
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
    win('A').client.linkBus.broadcast('watchlist', 'red', instrument('AAPL'));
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

    // Pre-takeover state retained on the (old) leader's bus core: two distinct types.
    win('C').client.linkBus.broadcast('prices', 'red', instrument('AAPL'));
    win('C').client.linkBus.broadcast('prices', 'red', timeRange('2026-01-01'));
    expect(seenB).toEqual([instrument('AAPL'), timeRange('2026-01-01')]);

    // The leader dies; B takes over. The barrier collects B's and C's session replays (their
    // linkJoins re-sync membership); A never re-attaches, so the timeout ends the barrier.
    win('A').connection.stop();
    await flush();
    expect(win('B').connection.role()).toBe('leader');
    fireBarrier();

    // (a) Per-type retention did NOT survive (spec'd: lost on leader change): a joiner right
    // after the takeover gets NO replay at all — neither retained type — before any new
    // broadcast could re-seed the successor's retention (a preserved-retention bug cannot hide
    // behind an overwrite here; Codex !281).
    const seenLate: Context[] = [];
    win('C').client.linkBus.onContext('late', (c) => seenLate.push(c));
    win('C').client.linkBus.join('late', 'red');
    expect(seenLate).toEqual([]);

    // (b) Membership survived the leader change — both directions, still origin-excluded.
    win('C').client.linkBus.broadcast('prices', 'red', instrument('MSFT'));
    expect(seenB).toEqual([instrument('AAPL'), timeRange('2026-01-01'), instrument('MSFT')]);
    expect(seenC).toEqual([]);
    win('B').client.linkBus.broadcast('watchlist', 'red', instrument('TSLA'));
    expect(seenC).toEqual([instrument('TSLA')]);
    expect(seenB).toHaveLength(3); // no self-echo of B's own broadcast
    expect(seenLate).toEqual([instrument('MSFT'), instrument('TSLA')]); // the late joiner is a member
  });

  it('takeover holds under ASYNC bus delivery: replay tails and a mid-barrier broadcast survive', async () => {
    // A queued hub: nothing is delivered until drain() — per-sender order preserved (as the real
    // BroadcastChannel guarantees), but every hop is deferred, so the barrier genuinely waits on
    // the replay TAIL (reattachDone), not on same-tick side effects (the !280 lesson).
    const members: BusChannel[] = [];
    let queue: { target: BusChannel; data: unknown }[] = [];
    const makeChannel = (): BusChannel => {
      const channel: BusChannel = {
        onmessage: null,
        postMessage(data: unknown): void {
          for (const other of members) {
            if (other !== channel) {
              queue.push({ target: other, data });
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
    const drain = (): void => {
      while (queue.length > 0) {
        const batch = queue;
        queue = [];
        for (const item of batch) {
          if (members.includes(item.target)) {
            item.target.onmessage?.({ data: item.data });
          }
        }
      }
    };

    const locks = fakeLockManager();
    const epochStore = memoryEpochStore();
    const barrierTasks: (() => void)[] = [];
    const make = (busKey: string) => {
      const connection = createFallbackConnection({
        workerOptions: {},
        busKey,
        locks,
        channel: makeChannel(),
        epochStore,
        schedule: () => () => undefined,
        delay: (task) => {
          barrierTasks.push(task);
          return () => undefined;
        },
        now: () => 0,
      });
      const client = createConnectionClient(connection, { url: 'ws://x/swp', devToken: 'dev' });
      return { connection, client };
    };

    const a = make('A');
    const b = make('B');
    const c = make('C');
    drain(); // whoIsLeader/announce settle: A leads, B + C follow
    expect(a.connection.role()).toBe('leader');

    const seenB: Context[] = [];
    b.client.linkBus.join('watchlist', 'red');
    b.client.linkBus.onContext('watchlist', (ctx) => seenB.push(ctx));
    c.client.linkBus.join('prices', 'red');
    drain();
    c.client.linkBus.broadcast('prices', 'red', instrument('AAPL'));
    drain();
    expect(seenB).toEqual([instrument('AAPL')]);

    // The leader dies. B accedes and barriers; C's whole replay (start → linkJoin →
    // reattachDone) travels the async bus.
    a.connection.stop();
    await flush();
    expect(b.connection.role()).toBe('leader');

    // A broadcast issued BEFORE C learns of the successor targets the dead leader and is lost —
    // the documented bounded-loss window (panel-linking.md §Failure modes: panels keep their
    // overlay and re-sync on the NEXT broadcast; the SharedWorker path recovers nothing at all
    // from a host death). Pinned here so the contract is explicit, not accidental.
    c.client.linkBus.broadcast('prices', 'red', instrument('MSFT'));
    drain(); // announce reaches C → C replays; the MSFT envelope died addressed to A

    // A broadcast issued AFTER the announce but WHILE the successor is still collecting (A never
    // re-attaches, so the barrier is still open) must queue BEHIND C's replayed join and deliver
    // after the boot — ordered, not lost, not duplicated.
    c.client.linkBus.broadcast('prices', 'red', instrument('NVDA'));
    drain();
    fireBarrierIfPending(barrierTasks); // the timeout path ends the barrier
    drain(); // post-boot deliveries fan back out

    expect(seenB).toEqual([instrument('AAPL'), instrument('NVDA')]); // MSFT: documented loss
    expect(c.connection.role()).toBe('follower');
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

    win('C').client.linkBus.broadcast('P', 'red', instrument('NVDA'));
    expect(seenB).toEqual([instrument('NVDA')]); // distinct (windowId, panelId) members re-synced
  });
});
