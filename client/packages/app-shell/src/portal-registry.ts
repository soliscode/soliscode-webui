/**
 * The app-shell's registry of open panel portals (issue #49). A framework-agnostic external store the shell
 * subscribes to (useSyncExternalStore) and renders as `createPortal(node, host, key)`. Each {@link
 * MountPortal} registration takes a monotonic token; `dispose` deletes the key ONLY if it still owns it —
 * so a stale unregister from a closed panel can't wipe a newer remount of the same viewKey (close→reopen
 * race). All updates are immutable Map swaps so the snapshot ref is stable between changes.
 */
import type { ReactNode } from 'react';

import type { MountPortal } from './portal-mount.js';

export interface PortalEntry {
  host: HTMLElement;
  node: ReactNode;
  /** The registration that owns the entry: a remount gets a new one (and so a fresh error boundary). */
  token: number;
}

export interface PortalRegistry {
  /** The seam handed to panel mounts. Stable for the registry's lifetime. */
  readonly mountPortal: MountPortal;
  /** Current portals (viewKey → entry); ref-stable between changes (for useSyncExternalStore). */
  getSnapshot: () => ReadonlyMap<string, PortalEntry>;
  subscribe: (listener: () => void) => () => void;
}

export function createPortalRegistry(): PortalRegistry {
  let mounts = new Map<string, PortalEntry>();
  // The current owner token per key — internal bookkeeping, kept OUT of the rendered snapshot.
  const owners = new Map<string, number>();
  const listeners = new Set<() => void>();
  let tokenSeq = 0;
  const commit = (next: Map<string, PortalEntry>): void => {
    mounts = next;
    for (const listener of listeners) {
      listener();
    }
  };
  const mountPortal: MountPortal = (viewKey, host) => {
    const token = (tokenSeq += 1);
    return {
      render: (node) => {
        owners.set(viewKey, token); // this registration now owns the key
        commit(new Map(mounts).set(viewKey, { host, node, token }));
      },
      dispose: () => {
        if (owners.get(viewKey) !== token) {
          return; // a newer remount owns this key now — leave it
        }
        owners.delete(viewKey);
        const next = new Map(mounts);
        next.delete(viewKey);
        commit(next);
      },
    };
  };
  return {
    mountPortal,
    getSnapshot: () => mounts,
    subscribe: (listener) => {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
  };
}
