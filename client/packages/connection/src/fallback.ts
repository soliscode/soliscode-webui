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
import type { ConnectionWorkerOptions } from './worker-core.js';

/** The persisted epoch counter's storage key (non-secret; connection.md §Envelope). */
export const EPOCH_STORAGE_KEY = 'swp.leader.epoch';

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
      host = startLeaderHost({ election, workerOptions: options.workerOptions });
      // The host takes over the host end: worker-core sets `onmessage` and `start()`s it, which
      // flushes — in order — everything the client posted while the election was unresolved.
      host.attach(hostEnd);
      cancelPing = schedule(() => {
        host?.sweepIdleFollowers();
      }, FOLLOWER_PING_INTERVAL_MS);
    },
    onLeaderChanged(_epoch, leaderKey): void {
      if (leaderKey === busKey || election.role() !== 'follower') {
        return;
      }
      // Follower: relay the client's traffic to the leader over the fenced bus, and start
      // liveness pings. postToLeader buffers nothing here — a leader is known by definition.
      hostEnd.onmessage = (event): void => {
        election.postToLeader(event.data);
      };
      hostEnd.start(); // flush anything buffered while electing, in order
      cancelPing?.();
      cancelPing = schedule(() => {
        election.ping();
      }, FOLLOWER_PING_INTERVAL_MS);
    },
    onPortTraffic(from, msg): void {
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
  });

  election.start();

  return {
    port: clientPort,
    role: () => election.role(),
    stop(): void {
      cancelPing?.();
      cancelPing = undefined;
      host?.stop();
      election.stop();
      channel?.close();
    },
  };
}
