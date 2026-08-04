/**
 * The no-SharedWorker fallback connection (ADR-0005; connection.md §Fallback details): glues the
 * leader election (leader-election.ts) and the leader host (leader-host.ts) behind the same
 * `{ port }` surface `createConnectionClient` uses for a SharedWorker, so window code cannot
 * tell the difference.
 *
 * The client holds one stable port forever. Its host-facing end is re-pointed as roles resolve:
 * while electing it buffers; as a follower it relays over the fenced bus; on accession the
 * leader host takes it over wholesale (worker-core owns its `onmessage` exactly as it owns a
 * SharedWorker `MessagePort`). Buffered traffic flushes in order at each resolution.
 *
 * Takeover (connection.md §Takeover re-attach) is ordered and loss-free: the promoted window
 * announces, tells its own client `hostChanged` (triggering the session replay), collects
 * re-attach traffic behind a bounded barrier — ended early once every recently-alive window has
 * replayed its `start` — and only THEN boots the host, seeded with the last cached
 * `STATE_SNAPSHOT`, so every route binds before `HELLO.resume` goes out. A surviving follower
 * of a changed leader likewise gets `hostChanged` and replays to the successor.
 *
 * Browser primitives are injectable for tests; defaults use `navigator.locks`,
 * `BroadcastChannel('swp-bus')` and a guarded `localStorage` epoch store. Solo mode (primitives
 * missing) runs the host directly — a degenerate leader with no bus.
 */
import { directPortPair, type HostPort } from './host-port.js';
import {
  BUS_CHANNEL_NAME,
  createLeaderElection,
  type BusChannel,
  type EpochStore,
  type LockManagerLike,
} from './leader-election.js';
import { FOLLOWER_PING_INTERVAL_MS, startLeaderHost, type LeaderHost } from './leader-host.js';
import type { ConnectionWorkerOptions, HostSnapshot } from './worker-core.js';

/** The persisted epoch counter's storage key (non-secret; connection.md §Envelope). */
export const EPOCH_STORAGE_KEY = 'swp.leader.epoch';
/** The takeover re-attach collection window (connection.md §Takeover re-attach step 3). */
export const TAKEOVER_BARRIER_MS = 300;
/** A window counts as recently-alive (barrier early-exit waits for it) within this horizon. */
const ALIVE_WINDOW_MS = FOLLOWER_PING_INTERVAL_MS * 2;

export interface FallbackConnectionOptions {
  /**
   * Build-time host config — the SAME trust rules as the SharedWorker entry apply (worker-core:
   * OIDC endpoints and the WS-origin allowlist must be build-time constants, never derived from
   * page state an XSS could steer). In fallback mode the host runs in-window, so this is a
   * documented custody degradation (doc 09 §Authentication flow, ADR-0005 amendment).
   */
  workerOptions: ConnectionWorkerOptions;
  /** This window's bus key; defaults to a fresh UUID per load. */
  busKey?: string;
  /** Injectable primitives (tests); defaults are the real browser APIs. */
  locks?: LockManagerLike;
  channel?: BusChannel;
  epochStore?: EpochStore;
  /** Injectable ping/sweep scheduler (tests); defaults to `setInterval`. */
  schedule?: (task: () => void, intervalMs: number) => () => void;
  /** Injectable one-shot timer (the takeover barrier); defaults to `setTimeout`. */
  delay?: (task: () => void, ms: number) => () => void;
  /** Injectable clock (liveness horizon); defaults to `Date.now`. */
  now?: () => number;
}

/** What the window's client construction needs — shaped like `SharedWorker` (`{ port }`). */
export interface FallbackConnection {
  readonly port: HostPort;
  /** This window's election role, for diagnostics ('leader' | 'follower' | …). */
  role(): string;
  /** Tear down timers + election (page unload; best-effort). */
  stop(): void;
}

/** A `localStorage`-backed epoch store, guarded for privacy modes that throw on access. */
function browserEpochStore(): EpochStore {
  return {
    load(): number {
      try {
        const raw = globalThis.localStorage.getItem(EPOCH_STORAGE_KEY);
        const parsed = raw === null ? 0 : Number.parseInt(raw, 10);
        return Number.isFinite(parsed) && parsed >= 0 ? parsed : 0;
      } catch {
        return 0; // storage unavailable — the election falls back to last-seen + 1
      }
    },
    store(epoch: number): void {
      try {
        globalThis.localStorage.setItem(EPOCH_STORAGE_KEY, String(epoch));
      } catch {
        // Storage unavailable: {epoch, leaderKey} fencing still holds (connection.md §Envelope).
      }
    },
  };
}

function defaultBusKey(): string {
  return typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function'
    ? crypto.randomUUID()
    : `bk-${String(Math.floor(Math.random() * 1_000_000_000))}`;
}

function defaultSchedule(task: () => void, intervalMs: number): () => void {
  const timer = setInterval(task, intervalMs);
  return () => {
    clearInterval(timer);
  };
}

function defaultDelay(task: () => void, ms: number): () => void {
  const timer = setTimeout(task, ms);
  return () => {
    clearTimeout(timer);
  };
}

/** The real `BroadcastChannel`, when present (undefined ⇒ solo mode). */
function browserChannel(): BusChannel | undefined {
  if (typeof BroadcastChannel === 'undefined') {
    return undefined;
  }
  return new BroadcastChannel(BUS_CHANNEL_NAME);
}

/** The real `navigator.locks`, when present (undefined ⇒ solo mode; needs a secure context). */
function browserLocks(): LockManagerLike | undefined {
  return typeof navigator === 'undefined' ? undefined : navigator.locks;
}

export function createFallbackConnection(options: FallbackConnectionOptions): FallbackConnection {
  const busKey = options.busKey ?? defaultBusKey();
  const epochStore = options.epochStore ?? browserEpochStore();
  const schedule = options.schedule ?? defaultSchedule;
  const delay = options.delay ?? defaultDelay;
  const now = options.now ?? Date.now;
  const locks = options.locks ?? browserLocks();
  // Solo mode when either primitive is missing: no bus coordination is possible, so the window
  // runs a degenerate leader host alone (connection.md §Availability and selection). The channel
  // is only honoured when locks exist — a bus without mutual exclusion could double-connect.
  const channel = locks === undefined ? undefined : (options.channel ?? browserChannel());

  // The client's stable port (client end) + the glue's host-facing end. While electing, the
  // host end buffers what the client posts (its own queue-until-start suffices: start() is
  // called only once a role resolves and a consumer's onmessage is in place).
  const [clientPort, hostEnd] = directPortPair();

  let host: LeaderHost | undefined;
  let cancelPing: (() => void) | undefined;
  /** The last accepted epoch (0 until any leader is known) — `> 0` on accession ⇒ a takeover. */
  let lastEpoch = 0;
  /** The last leader-published host state, cached as this window's takeover seed. */
  let cachedSnapshot: HostSnapshot | undefined;
  /** The incumbent's bus key — EXCLUDED from the takeover barrier's expected set (it is dead or
   * draining by definition; its drain announce would otherwise mark it "recently alive" and hold
   * the barrier open for a window that will never re-attach). */
  let previousLeader: string | undefined;
  /** Peers recently seen on the bus (any valid envelope) — the barrier's early-exit set. */
  const aliveKeys = new Map<string, number>();

  // Takeover re-attach barrier state (connection.md §Takeover re-attach): between accession and
  // host boot, replayed traffic queues here IN ORDER; the barrier ends at the timeout or as soon
  // as every expected window's replayed `start` has arrived.
  let barrierActive = false;
  let barrierQueue: { from: string; msg: unknown }[] = [];
  let barrierExpected = new Set<string>();
  const barrierReattached = new Set<string>();
  let cancelBarrier: (() => void) | undefined;

  const publishSnapshot = (snapshot: HostSnapshot): void => {
    election.publishSnapshot(snapshot);
  };

  /** Boot the host (seeded on takeover), hand it the local port, start the liveness sweep. */
  const bootHost = (initialState: HostSnapshot | undefined): void => {
    host = startLeaderHost({
      election,
      workerOptions: {
        ...options.workerOptions,
        initialState,
        // Every leader publishes its state so followers always hold a takeover seed.
        onStateChange: publishSnapshot,
      },
    });
    host.attach(hostEnd);
    cancelPing?.();
    cancelPing = schedule(() => {
      host?.sweepIdleFollowers();
    }, FOLLOWER_PING_INTERVAL_MS);
  };

  const endBarrier = (): void => {
    if (!barrierActive) {
      return;
    }
    barrierActive = false;
    cancelBarrier?.();
    cancelBarrier = undefined;
    bootHost(cachedSnapshot);
    // Flush the collected re-attach traffic, in arrival order: the local client's replay goes
    // straight into the (now host-owned) port handler; remote replays through the synthetic
    // ports. All routes bind here — BEFORE the flushed `start` opens the socket downstream.
    const queued = barrierQueue;
    barrierQueue = [];
    for (const item of queued) {
      if (item.from === busKey) {
        hostEnd.onmessage?.({ data: item.msg });
      } else {
        host?.deliverFrom(item.from, item.msg);
      }
    }
  };

  // A window counts as re-attached only on its end-of-replay marker — the `start` alone proves
  // nothing over an async channel: the subscribe/link tail could still be in flight, and booting
  // then would degrade its CONTINUOUS streams to re-snapshots (Codex !280). Per-sender ordering
  // (BroadcastChannel guarantees it) makes the marker proof the WHOLE replay was collected.
  const trackReattach = (from: string, msg: unknown): void => {
    if (
      typeof msg === 'object' &&
      msg !== null &&
      (msg as { type?: string }).type === 'reattachDone'
    ) {
      barrierReattached.add(from);
      for (const expected of barrierExpected) {
        if (!barrierReattached.has(expected)) {
          return;
        }
      }
      endBarrier();
    }
  };

  const election = createLeaderElection({
    busKey,
    // Solo mode bypasses the lock entirely inside the election (no channel ⇒ immediate
    // accession), so a dummy lock manager is never exercised there.
    locks: locks ?? { request: () => Promise.resolve() },
    channel,
    epochStore,
    onAccession(): void {
      cancelPing?.();
      cancelPing = undefined;
      if (lastEpoch === 0) {
        // First-ever leader: nothing to take over — boot directly (no seed, no barrier).
        bootHost(undefined);
        return;
      }
      // Takeover: collect re-attach state behind the barrier BEFORE booting the host, so every
      // route binds before its seeded HELLO.resume can go out (loss-free, connection.md).
      barrierActive = true;
      barrierQueue = [];
      barrierReattached.clear();
      const horizon = now() - ALIVE_WINDOW_MS;
      barrierExpected = new Set<string>([busKey]);
      for (const [key, seenMs] of aliveKeys) {
        // The incumbent never re-attaches — it is dead, or draining (whose announce refreshed
        // its liveness moments ago). Waiting for it would hold every takeover to the timeout.
        if (key !== previousLeader && seenMs >= horizon) {
          barrierExpected.add(key);
        }
      }
      hostEnd.onmessage = (event): void => {
        barrierQueue.push({ from: busKey, msg: event.data });
        trackReattach(busKey, event.data);
      };
      cancelBarrier = delay(endBarrier, TAKEOVER_BARRIER_MS);
      // Trigger our own client's session replay (it lands in the barrier queue synchronously).
      hostEnd.postMessage({ kind: 'hostChanged' });
    },
    onLeaderChanged(epoch, leaderKey): void {
      if (leaderKey === busKey) {
        lastEpoch = epoch;
        return;
      }
      const isTakeover = lastEpoch > 0;
      lastEpoch = epoch;
      previousLeader = leaderKey; // the incumbent to EXCLUDE if we accede next
      if (election.role() !== 'follower') {
        return;
      }
      // Follower: relay the client's traffic to the (new) leader over the fenced bus, and start
      // liveness pings. postToLeader buffers nothing here — a leader is known by definition.
      hostEnd.onmessage = (event): void => {
        election.postToLeader(event.data);
      };
      hostEnd.start(); // flush anything buffered while electing, in order
      cancelPing?.();
      cancelPing = schedule(() => {
        election.ping();
      }, FOLLOWER_PING_INTERVAL_MS);
      if (isTakeover) {
        // The host changed underneath this window: the client replays its session to the
        // successor (which is collecting re-attaches behind its barrier right now).
        hostEnd.postMessage({ kind: 'hostChanged' });
      }
    },
    onPortTraffic(from, msg): void {
      if (barrierActive) {
        barrierQueue.push({ from, msg });
        trackReattach(from, msg);
        return;
      }
      if (host !== undefined) {
        host.deliverFrom(from, msg);
      } else {
        // Follower: leader-originated traffic for this window's client.
        hostEnd.postMessage(msg);
      }
    },
    onFollowerPing(from): void {
      host?.recordPing(from);
    },
    onStateSnapshot(snapshot): void {
      cachedSnapshot = snapshot as HostSnapshot;
    },
    onEnvelopeFrom(from): void {
      aliveKeys.set(from, now());
    },
  });

  election.start();

  return {
    port: clientPort,
    role: () => election.role(),
    stop(): void {
      cancelBarrier?.();
      cancelBarrier = undefined;
      cancelPing?.();
      cancelPing = undefined;
      if (election.role() === 'follower') {
        // Graceful follower close: tell the leader to detach this window NOW (UNSUBSCRIBE its
        // streams, reap its link members) instead of waiting out the liveness TTL. The client's
        // own pagehide portClosing can land AFTER this teardown (listener registration order —
        // Codex !282), so the connection sends it itself before the channel closes.
        election.postToLeader({ type: 'portClosing' });
      }
      if (election.role() === 'leader') {
        // Graceful handoff: announce the drain so followers expect the takeover, then release
        // the lock — a queued follower promotes immediately instead of waiting on lock reaping.
        election.drain();
      }
      host?.stop();
      election.stop();
      channel?.close();
    },
  };
}
