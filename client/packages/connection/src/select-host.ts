/**
 * Connection-host selection ladder (ADR-0005; connection.md §Availability and selection):
 * `SharedWorker` present → the primary path; otherwise the leader fallback — which itself runs
 * solo (a degenerate leader, no bus) when `navigator.locks`/`BroadcastChannel` are missing.
 * `forceFallback` exercises the fallback on browsers that HAVE SharedWorker (the multi-tab e2e,
 * manual testing) — the fallback is a first-class, e2e-tested path, not an afterthought (ADR-0005).
 *
 * The app supplies `createWorker` (the Vite-bundled per-app SharedWorker entry stays app-owned)
 * and the SAME build-time `workerOptions` its worker entry uses — in fallback mode the host runs
 * in-window with those options (doc 09 fallback custody exception).
 */
import { createFallbackConnection } from './fallback.js';
import type { HostPort } from './host-port.js';
import type { ConnectionWorkerOptions } from './worker-core.js';

export interface ConnectionHostSelection {
  /** Shaped for `createConnectionClient` (`{ port }`). */
  readonly port: HostPort;
  /** Which rung of the ladder was taken. */
  readonly mode: 'shared-worker' | 'fallback';
  /** Election-role diagnostic: 'leader' | 'follower' | … in fallback mode; 'none' on the worker. */
  role(): string;
  /** Graceful teardown (fallback: leader drain + lock release; no-op on the worker path). */
  stop(): void;
}

export interface SelectConnectionHostOptions {
  /** Constructs the app's SharedWorker (Vite worker-URL bundling stays app-side). */
  createWorker: () => SharedWorker;
  /** The same build-time host config the app's worker entry bakes in. */
  workerOptions: ConnectionWorkerOptions;
  /** Take the fallback rung even when SharedWorker exists (testing/diagnostics). */
  forceFallback?: boolean;
}

export function selectConnectionHost(
  options: SelectConnectionHostOptions
): ConnectionHostSelection {
  if (options.forceFallback !== true && typeof SharedWorker !== 'undefined') {
    const worker = options.createWorker();
    return {
      port: worker.port,
      mode: 'shared-worker',
      role: () => 'none',
      stop: () => undefined,
    };
  }
  const fallback = createFallbackConnection({ workerOptions: options.workerOptions });
  // A closing leader tab hands off gracefully (drain announce + lock release) so a follower
  // promotes without waiting on browser lock reaping. Same pagehide semantics the client uses
  // for portClosing: a bfcache suspend (persisted) is NOT a close.
  if (typeof globalThis.addEventListener === 'function') {
    globalThis.addEventListener('pagehide', (event) => {
      if (!event.persisted) {
        fallback.stop();
      }
    });
  }
  return {
    port: fallback.port,
    mode: 'fallback',
    role: () => fallback.role(),
    stop: () => {
      fallback.stop();
    },
  };
}
