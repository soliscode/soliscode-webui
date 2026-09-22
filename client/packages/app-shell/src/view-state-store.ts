/**
 * Per-view SUBSCRIPTION STATE stores (ADR-0035 §4): what a view is currently showing — its source
 * health, whether a refresh is in flight, whether its rows are a truncated prefix.
 *
 * The same shape as the selection registry beside it, and for the same reason: the view owns the
 * subscription, the toolbar renders the chrome, and neither should have to reach into the other.
 *
 * It holds a CURRENT VALUE rather than delivering events. The signal this replaces was a per-frame
 * callback that nothing ever consumed, and a per-frame callback is the wrong shape here anyway: a
 * toolbar that mounts after the frame arrived would show a healthy panel for a failing source, which
 * looks exactly like the feature working.
 */
import { INITIAL_SUBSCRIPTION_STATE, type SubscriptionState } from '@soliscode/connection';

export interface ViewStateStore {
  /** What this view is showing (the initial state until its subscription says otherwise). */
  state(): SubscriptionState;
  /** The view → store push: adopt the state its subscription now reports. */
  set(next: SubscriptionState): void;
  /** Subscribe to changes; returns an unsubscribe. */
  subscribe(listener: () => void): () => void;
}

export function createViewStateStore(): ViewStateStore {
  let current: SubscriptionState = INITIAL_SUBSCRIPTION_STATE;
  const listeners = new Set<() => void>();
  return {
    state: () => current,
    set(next) {
      // Compared on EVERY field it promises to hold, not only the two the chrome renders today.
      // The store's type is a whole `SubscriptionState`, so `state()` going stale for a
      // pending-only change is a trap for the next reader rather than an optimisation — and
      // `pending` is exactly the field a reader would come here for (ADR-0035 slice 3b-i).
      if (
        next.health === current.health &&
        next.incomplete === current.incomplete &&
        next.data.kind === current.data.kind &&
        (next.data.kind !== 'known' ||
          current.data.kind !== 'known' ||
          next.data.pending === current.data.pending)
      ) {
        return; // no spurious repaint: the chrome re-renders on this
      }
      current = next;
      for (const listener of listeners) {
        listener();
      }
    },
    subscribe(listener) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };
}

/** A per-window registry of {@link ViewStateStore}s, keyed by `${panelId}/${viewId}`. */
export interface ViewStateRegistry {
  storeFor(viewKey: string): ViewStateStore;
  get(viewKey: string): ViewStateStore | undefined;
}

export function createViewStateRegistry(): ViewStateRegistry {
  const stores = new Map<string, ViewStateStore>();
  return {
    storeFor(viewKey) {
      let store = stores.get(viewKey);
      if (store === undefined) {
        store = createViewStateStore();
        stores.set(viewKey, store);
      }
      return store;
    },
    get: (viewKey) => stores.get(viewKey),
  };
}
