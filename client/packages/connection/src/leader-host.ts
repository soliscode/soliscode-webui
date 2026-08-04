/**
 * The leader window's connection host (ADR-0005; connection.md §Fallback details): runs the SAME
 * `runConnectionWorker` core the SharedWorker runs, against a synthetic scope. The leader's own
 * client attaches through {@link LeaderHost.attach} (fallback.ts hands it the host-facing end of
 * its in-memory pair); every follower window appears as one synthetic {@link HostPort} whose
 * outbound side is the fenced election bus. Panel-linking bus parity is therefore structural —
 * the same `LinkBusCore` instance serves both paths.
 *
 * Follower liveness (connection.md §Follower liveness): followers ping every
 * {@link FOLLOWER_PING_INTERVAL_MS}; a synthetic port silent for {@link FOLLOWER_TTL_INTERVALS}
 * intervals is detached through the host's own `portClosing` path — UNSUBSCRIBE for its streams,
 * link members reaped — exactly what a SharedWorker gets from a window's `pagehide`.
 */
import type { HostPort, HostScope } from './host-port.js';
import type { LeaderElection } from './leader-election.js';
import { runConnectionWorker, type ConnectionWorkerOptions } from './worker-core.js';

/** Follower liveness ping cadence (fallback.ts schedules it; the host only consumes). */
export const FOLLOWER_PING_INTERVAL_MS = 5_000;
/** Detach a follower silent for this many ping intervals (connection.md §Follower liveness). */
export const FOLLOWER_TTL_INTERVALS = 3;

export interface LeaderHostOptions {
  election: LeaderElection;
  workerOptions: ConnectionWorkerOptions;
  /** Injectable clock for tests; defaults to `Date.now`. */
  now?: () => number;
}

export interface LeaderHost {
  /** Attach a local window port (the leader's own client). The host takes over its `onmessage`. */
  attach(port: HostPort): void;
  /** Deliver fenced port traffic from a follower window (wire to `onPortTraffic`). */
  deliverFrom(busKey: string, msg: unknown): void;
  /** Record a follower liveness ping (wire to `onFollowerPing`). */
  recordPing(busKey: string): void;
  /** Detach every follower idle past the TTL. fallback.ts calls this on the ping interval. */
  sweepIdleFollowers(): void;
  /** Tear down the sweep state (the worker core itself has no teardown, like the SharedWorker). */
  stop(): void;
}

/** One follower window's presence on the host: its synthetic port + last liveness signal. */
interface FollowerEntry {
  port: HostPort;
  lastSeenMs: number;
}

export function startLeaderHost(options: LeaderHostOptions): LeaderHost {
  const { election, workerOptions } = options;
  const now = options.now ?? Date.now;

  const scope: HostScope = { onconnect: null };
  runConnectionWorker(scope, workerOptions);

  const followers = new Map<string, FollowerEntry>();
  let stopped = false;

  /** Get or create the synthetic port representing one follower window. */
  const followerPort = (busKey: string): FollowerEntry => {
    let entry = followers.get(busKey);
    if (entry === undefined) {
      const port: HostPort = {
        onmessage: null,
        postMessage(message: unknown): void {
          election.postToWindow(busKey, message);
        },
        start(): void {
          // Synthetic ports have no buffered-delivery phase — the bus is already flowing.
        },
      };
      entry = { port, lastSeenMs: now() };
      followers.set(busKey, entry);
      scope.onconnect?.({ ports: [port] });
    }
    return entry;
  };

  /** Detach one follower through the host's own full-detach path (portClosing). */
  const detach = (busKey: string, entry: FollowerEntry): void => {
    followers.delete(busKey);
    entry.port.onmessage?.({ data: { type: 'portClosing' } });
  };

  return {
    attach(port: HostPort): void {
      scope.onconnect?.({ ports: [port] });
    },

    deliverFrom(busKey: string, msg: unknown): void {
      if (stopped) {
        return;
      }
      const entry = followerPort(busKey);
      entry.lastSeenMs = now();
      // A follower announcing its own departure detaches it fully (and drops the synthetic port,
      // so a reload under a fresh busKey never aliases the old entry).
      if (
        typeof msg === 'object' &&
        msg !== null &&
        (msg as { type?: string }).type === 'portClosing'
      ) {
        detach(busKey, entry);
        return;
      }
      entry.port.onmessage?.({ data: msg });
    },

    recordPing(busKey: string): void {
      // Refresh only an EXISTING follower's liveness — a ping must not materialize a port
      // (attachment happens on real traffic; a ping-only window would otherwise get onconnect
      // greetings and join the broadcast fan-out from liveness alone; Codex !279).
      if (!stopped) {
        const entry = followers.get(busKey);
        if (entry !== undefined) {
          entry.lastSeenMs = now();
        }
      }
    },

    sweepIdleFollowers(): void {
      if (stopped) {
        return;
      }
      const deadline = now() - FOLLOWER_PING_INTERVAL_MS * FOLLOWER_TTL_INTERVALS;
      for (const [busKey, entry] of [...followers]) {
        if (entry.lastSeenMs < deadline) {
          detach(busKey, entry);
        }
      }
    },

    stop(): void {
      stopped = true;
      followers.clear();
    },
  };
}
