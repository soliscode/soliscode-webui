/**
 * The structural port seam between the connection host logic and whatever container runs it
 * (ADR-0005; connection.md §Fallback details). A real `MessagePort` satisfies {@link HostPort}
 * unchanged, so the SharedWorker path is untouched; the leader-fallback path feeds the SAME
 * `runConnectionWorker` synthetic ports that bridge `BroadcastChannel('swp-bus')` (remote
 * followers) or an in-memory pair (the leader window's own client).
 */

/**
 * Bivariant message-handler type (the standard method-extraction idiom): a DOM `MessagePort` —
 * whose handler takes the richer `MessageEvent` — must satisfy {@link HostPort} structurally,
 * while synthetic fallback ports invoke the handler with a bare `{ data }`. A plain function
 * property type would reject one direction or the other under strict function variance.
 */
type HostMessageHandler = {
  bivarianceHack(event: { data: unknown }): void;
}['bivarianceHack'];

/** What the host logic needs from a per-window port. `MessagePort` satisfies this structurally. */
export interface HostPort {
  postMessage(message: unknown): void;
  onmessage: HostMessageHandler | null;
  start(): void;
}

/** The connect event a host scope delivers — a real SharedWorker `MessageEvent` satisfies it. */
export interface HostConnectEvent {
  readonly ports: readonly HostPort[];
}

/** The scope the host logic binds its connect handler on (SharedWorker global, or synthetic). */
export interface HostScope {
  onconnect: ((event: HostConnectEvent) => void) | null;
}

/**
 * One end of a {@link directPortPair}. Deliberately a CLASS, not a self-referencing object
 * literal: Rollup's object-literal property tracking mis-proved the literal's late-bound `peer`
 * to be always-undefined (the mutation happens after the factory returns, outside its escape
 * analysis) and tree-shook the entire buffering path out of the production bundle — shipping a
 * port whose `postMessage` was an empty function. Class methods on `this` are exempt from that
 * analysis. Caught only in the built-dist e2e; the source-level unit tests can't see it.
 */
class DirectPortEnd implements HostPort {
  onmessage: HostPort['onmessage'] = null;
  /** Late-bound peer (the pair is created before the two ends can reference each other). */
  peer: DirectPortEnd | undefined = undefined;
  private started = false;
  private readonly queue: unknown[] = [];

  postMessage(message: unknown): void {
    this.peer?.deliver(message);
  }

  start(): void {
    this.started = true;
    while (this.queue.length > 0) {
      this.onmessage?.({ data: this.queue.shift() });
    }
  }

  /** The peer pushes inbound data here; queued until this side has started (with a listener). */
  deliver(data: unknown): void {
    if (this.started && this.onmessage) {
      this.onmessage({ data });
    } else {
      this.queue.push(data);
    }
  }
}

/**
 * An in-memory pair of {@link HostPort}s with `MessagePort`-like buffer-until-start semantics:
 * data posted before the receiving side called `start()` (or before it set a listener) queues
 * and flushes in order. Used to attach the leader window's own client to its in-window host —
 * no real `MessageChannel`, so delivery is synchronous and deterministic under test.
 */
export function directPortPair(): [HostPort, HostPort] {
  const a = new DirectPortEnd();
  const b = new DirectPortEnd();
  a.peer = b;
  b.peer = a;
  return [a, b];
}
