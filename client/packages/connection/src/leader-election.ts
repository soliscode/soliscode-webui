/**
 * Leader election + fenced message bus for the no-SharedWorker fallback (ADR-0005;
 * connection.md §Fallback details). Every window runs this shim: the first
 * `navigator.locks.request('swp-leader')` grant wins and runs the full connection host
 * (leader-host.ts); the rest proxy over `BroadcastChannel('swp-bus')` while their lock request
 * stays queued. Leader death releases the lock, promoting a waiting follower.
 *
 * The control plane AND all port traffic ride one channel with **epoch fencing**: the epoch is a
 * persisted counter bumped under the lock (only the holder writes ⇒ monotonic even for a fresh
 * window that never saw an announcement), and every party drops leader-originated traffic unless
 * BOTH the epoch and the origin key match the current `{epoch, leaderKey}` — a deposed leader
 * cannot ghost-drive followers. Pure logic over injected primitives (locks, channel, epoch
 * store), so it unit-tests without a browser; browser wiring lives in fallback.ts.
 */

/** Envelope/protocol version for `swp-bus` messages; a different `v` is dropped. */
export const BUS_VERSION = 1;
/** The well-known Web Locks resource name (connection.md §Fallback). */
export const LEADER_LOCK_NAME = 'swp-leader';
/** The well-known BroadcastChannel name (connection.md §Fallback). */
export const BUS_CHANNEL_NAME = 'swp-bus';
/** `to` value for a broadcast (control messages addressed to everyone). */
export const TO_ALL = '*';

/** Control messages (the data plane is `port` envelopes carrying opaque `msg` payloads). */
export type BusControl =
  /** Leader accession, and the reply to `whoIsLeader`. Establishes `{epoch, leaderKey}`. */
  | { kind: 'leaderAnnounce' }
  /** A starting window asking the current leader (if any) to announce itself. */
  | { kind: 'whoIsLeader' }
  /** Graceful leader shutdown: followers should expect a takeover. */
  | { kind: 'leaderDraining' }
  /** Follower liveness (connection.md §Follower liveness); the leader TTL-detaches silent ones. */
  | { kind: 'followerPing' }
  /** The takeover seed (slice 2): leader-published host state, cached by every follower. */
  | { kind: 'stateSnapshot'; snapshot: unknown };

/** One `swp-bus` message: control (`ctl`) or port traffic (`msg`), never both. */
export interface BusEnvelope {
  v: number;
  epoch: number;
  from: string;
  to: string;
  ctl?: BusControl;
  msg?: unknown;
}

/**
 * Bivariant handler type (the same method-extraction idiom as host-port.ts): lets the DOM
 * `BroadcastChannel` — whose handler takes the richer `MessageEvent` — satisfy {@link BusChannel}
 * structurally, while test fakes invoke the handler with a bare `{ data }`.
 */
type BusMessageHandler = {
  bivarianceHack(event: { data: unknown }): void;
}['bivarianceHack'];

/** The BroadcastChannel surface the election drives; tests pass a fake pair. */
export interface BusChannel {
  postMessage(data: unknown): void;
  onmessage: BusMessageHandler | null;
  close(): void;
}

/** The Web Locks surface the election drives (`navigator.locks`); tests grant/release manually. */
export interface LockManagerLike {
  request(
    name: string,
    options: { mode: 'exclusive' },
    callback: () => Promise<void>
  ): Promise<void>;
}

/** Persisted epoch counter (localStorage-backed in the browser; connection.md §Envelope). */
export interface EpochStore {
  load(): number;
  store(epoch: number): void;
}

export type ElectionRole = 'idle' | 'electing' | 'leader' | 'follower' | 'draining';

export interface LeaderElectionOptions {
  /** This window's per-load bus key (a UUID; also the `from` on everything it sends). */
  busKey: string;
  locks: LockManagerLike;
  /** Absent ⇒ solo mode: accede immediately, no bus (degenerate leader, nothing shared). */
  channel?: BusChannel;
  epochStore: EpochStore;
  /** This window became leader (epoch persisted + announce sent). Start the host now. */
  onAccession?: (epoch: number) => void;
  /** A new `{epoch, leaderKey}` was accepted — our own accession included. */
  onLeaderChanged?: (epoch: number, leaderKey: string) => void;
  /** The current leader announced a graceful drain (a takeover is imminent). */
  onDraining?: () => void;
  /** Fenced inbound port traffic addressed to this window (either role). */
  onPortTraffic?: (from: string, msg: unknown) => void;
  /** Leader only: a fenced follower liveness ping (leader-host TTL-tracks these). */
  onFollowerPing?: (from: string) => void;
  /** Leader only (slice 2): cache the published state snapshot for a future takeover. */
  onStateSnapshot?: (snapshot: unknown, epoch: number) => void;
  /**
   * Any structurally-valid envelope from a peer (before fencing): liveness signal feeding the
   * takeover re-attach barrier's early exit — the promoted leader waits only for windows that
   * were recently alive on the bus (connection.md §Takeover re-attach step 3).
   */
  onEnvelopeFrom?: (from: string) => void;
}

export interface LeaderElection {
  role(): ElectionRole;
  /** The currently-accepted epoch (0 until any leader is known). */
  epoch(): number;
  /** The current leader's bus key, or undefined until one is known. */
  leaderKey(): string | undefined;
  /** Enter the election: ask who leads, then queue on the lock. Idempotent. */
  start(): void;
  /**
   * Send port traffic to the current leader (follower role). Buffered until a leader is known —
   * the buffer flushes, in order, on the first accepted announcement (and on every later leader
   * change, the client replays its session itself — slice 2 — so no stale flush survives a
   * takeover unguarded).
   */
  postToLeader(msg: unknown): void;
  /** Leader: send port traffic to one follower window. */
  postToWindow(busKey: string, msg: unknown): void;
  /** Follower: send a liveness ping (fallback.ts schedules the interval). */
  ping(): void;
  /** Leader (slice 2): publish the host state snapshot for takeover seeding. */
  publishSnapshot(snapshot: unknown): void;
  /** Graceful leader shutdown: announce the drain and release the lock. */
  drain(): void;
  /** Tear down: release the lock (if held), close nothing external (the channel is injected). */
  stop(): void;
}

export function createLeaderElection(options: LeaderElectionOptions): LeaderElection {
  const { busKey, locks, channel, epochStore } = options;

  let role: ElectionRole = 'idle';
  let epoch = 0;
  let leaderKey: string | undefined;
  let started = false;
  let stopped = false;
  /** Resolving this releases the held lock (the request callback's pending promise). */
  let releaseLock: (() => void) | undefined;
  /** Port traffic queued while no leader is known (fenced flush on the first announcement). */
  const outbound: unknown[] = [];

  const post = (envelope: BusEnvelope): void => {
    // A native BroadcastChannel THROWS after close(); a late post during page teardown (e.g. the
    // client's own pagehide portClosing racing the connection's stop) must degrade silently — the
    // leader's liveness TTL is the backstop for anything a lost teardown message would have done.
    try {
      channel?.postMessage(envelope);
    } catch {
      // Channel closed mid-teardown: drop the envelope.
    }
  };

  // Accept another window's leadership (own-origin envelopes are filtered, so nextLeader is never
  // this window — a drained ex-leader that sees a successor's announce becomes its follower).
  const accept = (nextEpoch: number, nextLeader: string): void => {
    epoch = nextEpoch;
    leaderKey = nextLeader;
    role = 'follower';
    options.onLeaderChanged?.(epoch, nextLeader);
    // A leader exists: flush traffic queued while nobody led. Ordered, fenced to the new epoch.
    for (const msg of outbound.splice(0)) {
      post({ v: BUS_VERSION, epoch, from: busKey, to: nextLeader, msg });
    }
  };

  const accede = (): void => {
    role = 'leader';
    // The persisted counter is authoritative; `epoch` (last seen on the bus) is the fallback when
    // storage is unavailable (load() then returns 0 and the max keeps monotonicity best-effort).
    const next = Math.max(epochStore.load(), epoch) + 1;
    epochStore.store(next);
    epoch = next;
    leaderKey = busKey;
    // onAccession fires BEFORE the announce goes out: a peer may react to the announce
    // synchronously (a same-thread test hub, or a takeover replay racing ahead), and the new
    // leader must have its re-attach collection armed before the first peer message can land.
    options.onAccession?.(epoch);
    post({ v: BUS_VERSION, epoch, from: busKey, to: TO_ALL, ctl: { kind: 'leaderAnnounce' } });
    options.onLeaderChanged?.(epoch, busKey);
  };

  const onEnvelope = (data: unknown): void => {
    if (stopped || typeof data !== 'object' || data === null) {
      return;
    }
    const envelope = data as Partial<BusEnvelope>;
    if (
      envelope.v !== BUS_VERSION ||
      // A finite, safe, non-negative integer — an `epoch: Infinity` announce would otherwise win
      // the newer-epoch check and wedge every window behind a phantom leader forever (Codex !279).
      typeof envelope.epoch !== 'number' ||
      !Number.isSafeInteger(envelope.epoch) ||
      envelope.epoch < 0 ||
      typeof envelope.from !== 'string' ||
      typeof envelope.to !== 'string' ||
      envelope.from === busKey
    ) {
      return;
    }
    options.onEnvelopeFrom?.(envelope.from);
    const ctl = envelope.ctl;
    if (ctl?.kind === 'whoIsLeader') {
      // Any epoch: a fresh window knows none. Only the leader answers.
      if (role === 'leader') {
        post({ v: BUS_VERSION, epoch, from: busKey, to: TO_ALL, ctl: { kind: 'leaderAnnounce' } });
      }
      return;
    }
    if (ctl?.kind === 'leaderAnnounce') {
      // Leader-originated: accept only a NEWER epoch (a stale/deposed leader is dropped), or the
      // same epoch from the already-accepted leader (an idempotent re-announce).
      if (envelope.epoch > epoch) {
        accept(envelope.epoch, envelope.from);
      }
      return;
    }
    if (ctl?.kind === 'leaderDraining') {
      if (envelope.epoch === epoch && envelope.from === leaderKey) {
        options.onDraining?.();
      }
      return;
    }
    // Everything below is fenced to the CURRENT {epoch, leaderKey}.
    if (envelope.epoch !== epoch) {
      return;
    }
    if (ctl?.kind === 'followerPing') {
      // Follower-originated, addressed to the leader: only the current leader consumes it.
      if (role === 'leader' && envelope.to === busKey) {
        options.onFollowerPing?.(envelope.from);
      }
      return;
    }
    if (ctl?.kind === 'stateSnapshot') {
      // Leader-originated: every follower caches it as the takeover seed (slice 2).
      if (envelope.from === leaderKey) {
        options.onStateSnapshot?.(ctl.snapshot, envelope.epoch);
      }
      return;
    }
    if (envelope.msg !== undefined && envelope.to === busKey) {
      // Port traffic: follower→leader must come from a known window TO the current leader (us);
      // leader→follower must come FROM the current leader. Both reduce to: addressed to me, and
      // (I am the leader, or it came from the leader).
      if (role === 'leader' || envelope.from === leaderKey) {
        options.onPortTraffic?.(envelope.from, envelope.msg);
      }
    }
  };

  return {
    role: () => role,
    epoch: () => epoch,
    leaderKey: () => leaderKey,

    start(): void {
      if (started || stopped) {
        return;
      }
      started = true;
      if (channel) {
        channel.onmessage = (event) => {
          onEnvelope(event.data);
        };
      }
      role = 'electing';
      if (!channel) {
        // Solo mode: no bus ⇒ nothing to coordinate with; accede immediately (still lock-guarded
        // in the browser via fallback.ts so two solo tabs on one origin cannot double-connect).
        accede();
        return;
      }
      post({ v: BUS_VERSION, epoch: 0, from: busKey, to: TO_ALL, ctl: { kind: 'whoIsLeader' } });
      void locks.request(LEADER_LOCK_NAME, { mode: 'exclusive' }, () => {
        return new Promise<void>((resolve) => {
          if (stopped) {
            resolve();
            return;
          }
          releaseLock = resolve;
          accede();
        });
      });
    },

    postToLeader(msg: unknown): void {
      if (leaderKey === undefined || leaderKey === busKey) {
        outbound.push(msg);
        return;
      }
      post({ v: BUS_VERSION, epoch, from: busKey, to: leaderKey, msg });
    },

    postToWindow(target: string, msg: unknown): void {
      if (role === 'leader') {
        post({ v: BUS_VERSION, epoch, from: busKey, to: target, msg });
      }
    },

    ping(): void {
      if (role === 'follower' && leaderKey !== undefined) {
        post({
          v: BUS_VERSION,
          epoch,
          from: busKey,
          to: leaderKey,
          ctl: { kind: 'followerPing' },
        });
      }
    },

    publishSnapshot(snapshot: unknown): void {
      if (role === 'leader') {
        post({
          v: BUS_VERSION,
          epoch,
          from: busKey,
          to: TO_ALL,
          ctl: { kind: 'stateSnapshot', snapshot },
        });
      }
    },

    drain(): void {
      if (role !== 'leader') {
        return;
      }
      role = 'draining';
      post({ v: BUS_VERSION, epoch, from: busKey, to: TO_ALL, ctl: { kind: 'leaderDraining' } });
      releaseLock?.();
      releaseLock = undefined;
      role = 'idle';
    },

    stop(): void {
      stopped = true;
      role = 'idle';
      releaseLock?.();
      releaseLock = undefined;
      if (channel) {
        channel.onmessage = null;
      }
    },
  };
}
