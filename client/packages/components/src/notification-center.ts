import type { NotificationActionData, NotificationSeverity } from '@soliscode/connection';

export type { NotificationActionData, NotificationSeverity };

/**
 * A notification in the store (notification-center.md). Mirrors the wire payload plus client-only fields:
 * {@code origin} (server-pushed vs client-raised) and {@code ack} (session-local read/dismiss state).
 */
export interface Notification {
  id: string;
  severity: NotificationSeverity;
  title: string;
  body?: string;
  eventClass: string;
  ts: number;
  actions: NotificationActionData[];
  origin: 'server' | 'client';
  ack?: { by: 'user'; ts: number };
  /**
   * Healed history (doc 08 §Notification recovery, #51): ingested via {@link NotificationCenter.ingestBackfill}
   * — panel-only presentation (the toast presenter and sound engine skip it), still counted unacked.
   */
  backfill?: boolean;
}

/** A client-raised notification (command reject/timeout, error boundaries) — the store assigns id/ts. */
export interface ClientNotification {
  severity: NotificationSeverity;
  title: string;
  body?: string;
  eventClass?: string;
  actions?: NotificationActionData[];
}

export interface NotificationCenter {
  /**
   * Ingest a server-pushed notification (deduped by id; the connection adapter maps frames to these).
   * Returns whether it was accepted (false = a duplicate id was ignored) so callers can gate side
   * effects like sound on a genuinely-new notification.
   */
  ingest(notification: Notification): boolean;
  /**
   * Ingest healed history (#51): deduped by id like {@link ingest}, but inserted at its ts-ordered
   * position in the newest-first ring (a blind head-unshift would corrupt panel order — backfill is
   * usually OLDER than live items) and flagged {@code backfill} so presentation stays panel-only.
   * Returns whether it was accepted.
   */
  ingestBackfill(notification: Notification): boolean;
  /** Raise a client-originated notification; returns its generated id. */
  raise(notification: ClientNotification): string;
  ack(id: string): void;
  ackAll(filter?: { severity?: NotificationSeverity }): void;
  /** The bounded ring, newest first. */
  list(): readonly Notification[];
  /** Count of un-acked notifications per severity. */
  unackBySeverity(): Readonly<Record<NotificationSeverity, number>>;
  onChange(listener: () => void): () => void;
}

export interface NotificationCenterOptions {
  /** Max notifications retained (oldest evicted past this). Default 500; non-finite/<1 → 500. */
  capacity?: number;
  /** Clock for ts stamping (injectable for tests). Default {@link Date.now}. */
  now?: () => number;
  /** Id generator for client-raised notifications (injectable for tests). Default a random uuid. */
  idgen?: () => string;
}

const SEVERITIES: NotificationSeverity[] = ['info', 'success', 'warning', 'error', 'critical'];

/**
 * The notification store (notification-center.md): a bounded ring (newest first), dedupe by id, and
 * session-local ack state — React-free so it can be shared across the worker bridge and any UI. Inputs
 * are server {@link ingest} and client {@link raise}; consumers subscribe via {@link onChange}.
 */
export function createNotificationCenter(
  options: NotificationCenterOptions = {}
): NotificationCenter {
  const requested = options.capacity ?? 500;
  // Guard the bounded-memory invariant: NaN/Infinity/<1 would disable eviction.
  const capacity = Number.isFinite(requested) && requested >= 1 ? Math.floor(requested) : 500;
  const now = options.now ?? (() => Date.now());
  const idgen = options.idgen ?? (() => `client-${globalThis.crypto.randomUUID()}`);
  const items: Notification[] = []; // working ring, newest first
  const ids = new Set<string>();
  const listeners = new Set<() => void>();
  // Published immutable snapshot: stable identity until a real change (useSyncExternalStore-friendly).
  let snapshot: readonly Notification[] = [];

  const publish = (): void => {
    snapshot = items.slice();
    for (const listener of listeners) {
      listener();
    }
  };

  const evictPastCapacity = (): void => {
    while (items.length > capacity) {
      const evicted = items.pop();
      if (evicted) {
        ids.delete(evicted.id);
      }
    }
  };

  const add = (notification: Notification): boolean => {
    if (ids.has(notification.id)) {
      return false; // dedupe by id (multi-window / resume backfill show each once)
    }
    ids.add(notification.id);
    Object.freeze(notification.actions);
    items.unshift(Object.freeze(notification));
    evictPastCapacity();
    return true;
  };

  // Backfill takes the ts-ordered path (#51): walk forward from the head (newest first) to the first
  // item at-or-older and insert there — healed history is usually older than live items, and a blind
  // unshift would show it above them in the panel.
  const addOrdered = (notification: Notification): boolean => {
    if (ids.has(notification.id)) {
      return false;
    }
    ids.add(notification.id);
    Object.freeze(notification.actions);
    let index = 0;
    // Equal-inclusive walk: same-ts items keep their relative (arrival) order — wire micros collapse
    // to millis, so ties are common; the new arrival slots BELOW its equal-ts peers, never above.
    while (index < items.length && (items[index]?.ts ?? 0) >= notification.ts) {
      index += 1;
    }
    items.splice(index, 0, Object.freeze(notification));
    evictPastCapacity();
    return true;
  };

  return {
    ingest(notification) {
      const added = add({ ...notification, origin: 'server' });
      if (added) {
        publish();
      }
      return added;
    },

    ingestBackfill(notification) {
      const added = addOrdered({ ...notification, origin: 'server', backfill: true });
      if (added) {
        publish();
      }
      return added;
    },

    raise(notification) {
      const id = idgen();
      add({
        id,
        severity: notification.severity,
        title: notification.title,
        body: notification.body,
        eventClass: notification.eventClass ?? '',
        ts: now(),
        actions: notification.actions ?? [],
        origin: 'client',
      });
      publish();
      return id;
    },

    ack(id) {
      const index = items.findIndex((n) => n.id === id);
      const item = index >= 0 ? items[index] : undefined;
      if (item && !item.ack) {
        // Replace (new identity) rather than mutate — so React rows memoized on identity re-render.
        items[index] = Object.freeze({ ...item, ack: { by: 'user' as const, ts: now() } });
        publish();
      }
    },

    ackAll(filter) {
      const stamp = { by: 'user' as const, ts: now() };
      let changed = false;
      for (let i = 0; i < items.length; i += 1) {
        const item = items[i];
        if (item && !item.ack && (!filter?.severity || item.severity === filter.severity)) {
          items[i] = Object.freeze({ ...item, ack: stamp });
          changed = true;
        }
      }
      if (changed) {
        publish();
      }
    },

    list() {
      return snapshot;
    },

    unackBySeverity() {
      const counts: Record<NotificationSeverity, number> = {
        info: 0,
        success: 0,
        warning: 0,
        error: 0,
        critical: 0,
      };
      for (const item of items) {
        if (!item.ack) {
          counts[item.severity] += 1;
        }
      }
      return counts;
    },

    onChange(listener) {
      listeners.add(listener);
      return () => listeners.delete(listener);
    },
  };
}

export { SEVERITIES };
