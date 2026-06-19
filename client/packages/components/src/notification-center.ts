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
  /** Ingest a server-pushed notification (deduped by id; the connection adapter maps frames to these). */
  ingest(notification: Notification): void;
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
  /** Max notifications retained (oldest evicted past this). Default 500. */
  capacity?: number;
  /** Clock for ts stamping (injectable for tests). Default {@link Date.now}. */
  now?: () => number;
}

const SEVERITIES: NotificationSeverity[] = ['info', 'success', 'warning', 'error', 'critical'];

/**
 * The notification store (notification-center.md): a bounded ring (newest first), dedupe by id, and
 * session-local ack state — React-free so it can be shared across the worker bridge and any UI. Inputs
 * are server {@link ingest} and client {@link raise}; consumers subscribe via {@link onChange}.
 */
export function createNotificationCenter(options: NotificationCenterOptions = {}): NotificationCenter {
  const capacity = Math.max(1, options.capacity ?? 500);
  const now = options.now ?? (() => Date.now());
  const items: Notification[] = []; // newest first
  const ids = new Set<string>();
  const listeners = new Set<() => void>();
  let raiseSeq = 0;

  const emit = (): void => {
    for (const listener of listeners) {
      listener();
    }
  };

  const add = (notification: Notification): boolean => {
    if (ids.has(notification.id)) {
      return false; // dedupe by id (multi-window / resume backfill show each once)
    }
    ids.add(notification.id);
    items.unshift(notification);
    while (items.length > capacity) {
      const evicted = items.pop();
      if (evicted) {
        ids.delete(evicted.id);
      }
    }
    return true;
  };

  return {
    ingest(notification) {
      if (add({ ...notification, origin: 'server' })) {
        emit();
      }
    },

    raise(notification) {
      raiseSeq += 1;
      const id = `client-${String(raiseSeq)}`;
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
      emit();
      return id;
    },

    ack(id) {
      const item = items.find((n) => n.id === id);
      if (item && !item.ack) {
        item.ack = { by: 'user', ts: now() };
        emit();
      }
    },

    ackAll(filter) {
      const stamp = { by: 'user' as const, ts: now() };
      let changed = false;
      for (const item of items) {
        if (!item.ack && (!filter?.severity || item.severity === filter.severity)) {
          item.ack = stamp;
          changed = true;
        }
      }
      if (changed) {
        emit();
      }
    },

    list() {
      return items;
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
