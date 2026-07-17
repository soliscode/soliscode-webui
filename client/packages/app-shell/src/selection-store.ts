/**
 * Per-view selection stores (ADR-0019 Phase B, B0). A table view's grid feeds its current selection set
 * here (via {@link SelectionStore.set}); the action surfaces (B3) subscribe and re-evaluate view/row
 * action enablement when it changes. The store is a small observable, deliberately OFF the data plane —
 * the grid only pushes on a genuine selection-set change (not on a data rebind), so this stays low-rate.
 */
import type { GridSelectionSnapshot } from '@soliscode/components';

import type { SelectionSnapshot } from './action-context.js';

const EMPTY: SelectionSnapshot = { count: 0, keys: [], rows: [] };

export interface SelectionStore {
  /** The current selection snapshot ({@link EMPTY} until the view reports one). */
  snapshot(): SelectionSnapshot;
  /** The grid → store push: adopt the grid's current selection set (keys + point-in-time row values). */
  set(grid: GridSelectionSnapshot): void;
  /** Reset to the empty selection (called when the view unmounts, so a stale snapshot never lingers). */
  clear(): void;
  /** Subscribe to selection-set changes; returns an unsubscribe. */
  subscribe(listener: () => void): () => void;
}

export function createSelectionStore(): SelectionStore {
  let current: SelectionSnapshot = EMPTY;
  const listeners = new Set<() => void>();
  const notify = (): void => {
    for (const listener of listeners) {
      listener();
    }
  };
  return {
    snapshot: () => current,
    set(grid) {
      current = {
        count: grid.keys.length,
        // Clone so the snapshot is immutable from the caller's perspective (independent of the grid array).
        keys: [...grid.keys],
        // A guard reads `selection.rows[i].<col>` — expose each row's fields + its reserved `key`.
        rows: grid.rows.map((row) => ({ ...row.fields, key: row.key })),
      };
      notify();
    },
    clear() {
      if (current === EMPTY) {
        return; // already empty — no spurious notification
      }
      current = EMPTY;
      notify();
    },
    subscribe(listener) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };
}

/**
 * A per-window registry of {@link SelectionStore}s, keyed by `${panelId}/${viewId}`. The table-view mount
 * populates a view's store; the action surfaces (B3) look it up to read + subscribe to that view's
 * selection. `storeFor` gets-or-creates so the mount and the surface agree on the same store instance.
 */
export interface ViewSelectionRegistry {
  storeFor(viewKey: string): SelectionStore;
  get(viewKey: string): SelectionStore | undefined;
}

export function createViewSelectionRegistry(): ViewSelectionRegistry {
  const stores = new Map<string, SelectionStore>();
  return {
    storeFor(viewKey) {
      let store = stores.get(viewKey);
      if (store === undefined) {
        store = createSelectionStore();
        stores.set(viewKey, store);
      }
      return store;
    },
    get: (viewKey) => stores.get(viewKey),
  };
}
