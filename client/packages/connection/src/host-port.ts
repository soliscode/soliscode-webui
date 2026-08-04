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

interface DirectPort extends HostPort {
  /** The peer pushes inbound data here; queued until this side has started (with a listener). */
  deliver(data: unknown): void;
  /** Late-bound peer (the pair is created before the two ends can reference each other). */
  peer?: DirectPort;
}

/**
 * An in-memory pair of {@link HostPort}s with `MessagePort`-like buffer-until-start semantics:
 * data posted before the receiving side called `start()` (or before it set a listener) queues
 * and flushes in order. Used to attach the leader window's own client to its in-window host —
 * no real `MessageChannel`, so delivery is synchronous and deterministic under test.
 */
export function directPortPair(): [HostPort, HostPort] {
  const makeEnd = (): DirectPort => {
    const queue: unknown[] = [];
    let started = false;
    const end: DirectPort = {
      onmessage: null,
      peer: undefined,
      postMessage(message: unknown): void {
        end.peer?.deliver(message);
      },
      start(): void {
        started = true;
        while (queue.length > 0) {
          end.onmessage?.({ data: queue.shift() });
        }
      },
      deliver(data: unknown): void {
        if (started && end.onmessage) {
          end.onmessage({ data });
        } else {
          queue.push(data);
        }
      },
    };
    return end;
  };
  const a = makeEnd();
  const b = makeEnd();
  a.peer = b;
  b.peer = a;
  return [a, b];
}
