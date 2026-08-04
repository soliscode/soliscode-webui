import { describe, expect, it } from 'vitest';

import {
  BUS_VERSION,
  createLeaderElection,
  TO_ALL,
  type BusChannel,
  type BusEnvelope,
  type EpochStore,
  type LeaderElectionOptions,
  type LockManagerLike,
} from './leader-election.js';

/**
 * A hub of fake BroadcastChannels with real semantics: a post reaches every OTHER member's
 * handler synchronously, never the poster's own.
 */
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
  /** Inject a raw envelope from a phantom party (a deposed/forged sender not in the hub). */
  const inject = (data: unknown): void => {
    for (const member of members) {
      member.onmessage?.({ data });
    }
  };
  return { make, inject };
}

/**
 * A fake Web Locks manager: exclusive single-holder, FIFO grant order, synchronous grant when
 * free. Release (the held callback's promise resolving) grants the next waiter on a microtask —
 * tests `await flush()` after a drain to let the takeover land.
 */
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

/** The per-origin persisted epoch counter (localStorage in the browser — SHARED by all windows). */
function memoryEpochStore(): EpochStore & { value: number } {
  const store = {
    value: 0,
    load: (): number => store.value,
    store: (epoch: number): void => {
      store.value = epoch;
    },
  };
  return store;
}

/** One microtask flush (lock release → next grant rides a `.then`). */
const flush = (): Promise<void> => Promise.resolve();

interface WindowHarness {
  election: ReturnType<typeof createLeaderElection>;
  accessions: number[];
  leaderChanges: { epoch: number; leaderKey: string }[];
  drains: number;
  traffic: { from: string; msg: unknown }[];
  pings: string[];
  snapshots: { snapshot: unknown; epoch: number }[];
}

function makeWindow(
  busKey: string,
  shared: { hub: ReturnType<typeof busHub>; locks: LockManagerLike; epochStore: EpochStore },
  overrides: Partial<LeaderElectionOptions> = {}
): WindowHarness {
  const harness: WindowHarness = {
    election: undefined as unknown as WindowHarness['election'],
    accessions: [],
    leaderChanges: [],
    drains: 0,
    traffic: [],
    pings: [],
    snapshots: [],
  };
  harness.election = createLeaderElection({
    busKey,
    locks: shared.locks,
    channel: shared.hub.make(),
    epochStore: shared.epochStore,
    onAccession: (epoch) => harness.accessions.push(epoch),
    onLeaderChanged: (epoch, leaderKey) => harness.leaderChanges.push({ epoch, leaderKey }),
    onDraining: () => {
      harness.drains += 1;
    },
    onPortTraffic: (from, msg) => harness.traffic.push({ from, msg }),
    onFollowerPing: (from) => harness.pings.push(from),
    onStateSnapshot: (snapshot, epoch) => harness.snapshots.push({ snapshot, epoch }),
    ...overrides,
  });
  return harness;
}

function sharedEnv() {
  return { hub: busHub(), locks: fakeLockManager(), epochStore: memoryEpochStore() };
}

describe('leader election (ADR-0005 fallback; connection.md §Fallback details)', () => {
  it('solo mode (no channel): accedes immediately and persists the bumped epoch', () => {
    const epochStore = memoryEpochStore();
    epochStore.value = 4;
    const accessions: number[] = [];
    const election = createLeaderElection({
      busKey: 'solo',
      locks: fakeLockManager(),
      epochStore,
      onAccession: (epoch) => accessions.push(epoch),
    });
    election.start();
    expect(election.role()).toBe('leader');
    expect(accessions).toEqual([5]);
    expect(epochStore.value).toBe(5);
  });

  it('first lock grant wins; the second window becomes its follower via the announce', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    expect(a.election.role()).toBe('leader');
    expect(a.accessions).toEqual([1]);
    expect(b.election.role()).toBe('follower');
    expect(b.election.leaderKey()).toBe('A');
    expect(b.election.epoch()).toBe(1);
  });

  it('a late-starting window learns the leader by asking whoIsLeader', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    a.election.start();
    // C starts long after the accession announce is gone — its whoIsLeader gets the reply.
    const c = makeWindow('C', env);
    c.election.start();
    expect(c.election.role()).toBe('follower');
    expect(c.election.leaderKey()).toBe('A');
  });

  it('buffers postToLeader while nobody leads and flushes in order to the elected leader', () => {
    const env = sharedEnv();
    // B starts alone with a lock manager that never grants (a hung request), so nobody leads yet.
    const neverGrant: LockManagerLike = { request: () => Promise.resolve() };
    const b = makeWindow('B', { ...env, locks: neverGrant });
    b.election.start();
    b.election.postToLeader({ n: 1 });
    b.election.postToLeader({ n: 2 });

    const a = makeWindow('A', env);
    a.election.start(); // accedes and announces — B's buffer flushes to A, in order
    expect(a.traffic).toEqual([
      { from: 'B', msg: { n: 1 } },
      { from: 'B', msg: { n: 2 } },
    ]);
  });

  it('routes port traffic only to its addressee, in both directions', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    const c = makeWindow('C', env);
    a.election.start();
    b.election.start();
    c.election.start();

    b.election.postToLeader({ req: 'from-b' });
    expect(a.traffic).toEqual([{ from: 'B', msg: { req: 'from-b' } }]);
    expect(c.traffic).toEqual([]);

    a.election.postToWindow('C', { push: 'to-c' });
    expect(c.traffic).toEqual([{ from: 'A', msg: { push: 'to-c' } }]);
    expect(b.traffic).toEqual([]);
  });

  it('drops traffic carrying a stale epoch or a non-leader origin (fencing)', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    // A deposed leader (epoch 0 < current 1) ghost-driving B's port: dropped.
    const stale: BusEnvelope = { v: BUS_VERSION, epoch: 0, from: 'X', to: 'B', msg: { evil: 1 } };
    env.hub.inject(stale);
    // A same-epoch envelope from a window that is NOT the leader, addressed to a follower: dropped.
    const forged: BusEnvelope = { v: BUS_VERSION, epoch: 1, from: 'C', to: 'B', msg: { evil: 2 } };
    env.hub.inject(forged);
    // A wrong protocol version: dropped.
    const wrongV: BusEnvelope = { v: 99, epoch: 1, from: 'A', to: 'B', msg: { evil: 3 } };
    env.hub.inject(wrongV);

    expect(b.traffic).toEqual([]);
  });

  it('graceful drain announces, releases the lock, and the queued follower takes over at epoch+1', async () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    a.election.drain();
    expect(b.drains).toBe(1);
    await flush(); // the released lock grants B's queued request

    expect(b.election.role()).toBe('leader');
    expect(b.accessions).toEqual([2]);
    // The drained ex-leader accepted its successor.
    expect(a.election.role()).toBe('follower');
    expect(a.election.leaderKey()).toBe('B');
    expect(a.election.epoch()).toBe(2);
  });

  it('a fresh window that never saw an announcement still takes a higher epoch (persisted store)', async () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    a.election.start();
    expect(a.accessions).toEqual([1]);
    a.election.drain(); // A leaves; nobody observed epoch 1 on the bus
    await flush();

    const fresh = makeWindow('F', env);
    fresh.election.start();
    expect(fresh.accessions).toEqual([2]); // store-backed, NOT lastSeen(0)+1
  });

  it('falls back to lastSeenEpoch+1 when the epoch store is unavailable', async () => {
    const env = sharedEnv();
    const broken: EpochStore = { load: () => 0, store: () => undefined };
    const a = makeWindow('A', { ...env, epochStore: broken });
    const b = makeWindow('B', { ...env, epochStore: broken });
    a.election.start();
    b.election.start();
    expect(a.accessions).toEqual([1]);

    a.election.drain();
    await flush();
    // B saw epoch 1 announced; the broken store loads 0, so max(0, 1) + 1 keeps monotonicity.
    expect(b.accessions).toEqual([2]);
  });

  it('delivers follower pings to the leader only, epoch-fenced', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    b.election.ping();
    expect(a.pings).toEqual(['B']);

    // A stale-epoch ping (a follower that never adopted the current leader): dropped.
    const stale: BusEnvelope = {
      v: BUS_VERSION,
      epoch: 0,
      from: 'Z',
      to: 'A',
      ctl: { kind: 'followerPing' },
    };
    env.hub.inject(stale);
    expect(a.pings).toEqual(['B']);
  });

  it('followers cache the leader state snapshot; a non-leader snapshot is dropped', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    a.election.publishSnapshot({ resumeToken: 'r-1' });
    expect(b.snapshots).toEqual([{ snapshot: { resumeToken: 'r-1' }, epoch: 1 }]);

    const forged: BusEnvelope = {
      v: BUS_VERSION,
      epoch: 1,
      from: 'C',
      to: TO_ALL,
      ctl: { kind: 'stateSnapshot', snapshot: { resumeToken: 'evil' } },
    };
    env.hub.inject(forged);
    expect(b.snapshots).toHaveLength(1);
  });

  it('rejects a malformed epoch: an Infinity announce cannot install a phantom leader', () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    // Would wedge every window behind an unbeatable phantom forever if accepted (Codex !279).
    const phantom: BusEnvelope = {
      v: BUS_VERSION,
      epoch: Number.POSITIVE_INFINITY,
      from: 'PHANTOM',
      to: TO_ALL,
      ctl: { kind: 'leaderAnnounce' },
    };
    env.hub.inject(phantom);
    env.hub.inject({ ...phantom, epoch: Number.NaN });
    env.hub.inject({ ...phantom, epoch: 1.5 });
    env.hub.inject({ ...phantom, epoch: -1 });

    expect(b.election.leaderKey()).toBe('A'); // still the real leader
    expect(b.election.epoch()).toBe(1);
    // And the real election remains functional past the injection attempts.
    b.election.postToLeader({ n: 1 });
    expect(a.traffic).toEqual([{ from: 'B', msg: { n: 1 } }]);
  });

  it('a stopped election releases the lock so a peer can accede', async () => {
    const env = sharedEnv();
    const a = makeWindow('A', env);
    const b = makeWindow('B', env);
    a.election.start();
    b.election.start();

    a.election.stop(); // crash-adjacent teardown (no drain announce)
    await flush();
    expect(b.election.role()).toBe('leader');
    expect(b.accessions).toEqual([2]);
  });
});
