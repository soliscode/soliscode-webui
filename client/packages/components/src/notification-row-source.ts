import type { PanelRow } from '@soliscode/connection';

import type { GridRowSource } from './grid.js';
import type {
  Notification,
  NotificationCenter,
  NotificationSeverity,
} from './notification-center.js';

/**
 * A {@link GridRowSource} over the {@link NotificationCenter} (notification-center.md): the bounded
 * store, newest-first, optionally filtered by severity, projected to grid rows. The panel is small and
 * bounded, so filtering runs locally here rather than over a server subscription. `key` is the
 * notification id (so a row action can look the notification back up); columns are
 * `ts` (UTC HH:MM:SS), `severity`, `title`, `eventClass`, and `ack` (✓ when acknowledged).
 */
export interface NotificationRowSource extends GridRowSource {
  /** Show only this severity (or all when undefined); notifies subscribers so the grid re-renders. */
  setSeverityFilter(severity: NotificationSeverity | undefined): void;
  dispose(): void;
}

/** The grid column ids the notification panel renders, in order. */
export const NOTIFICATION_COLUMNS = ['ts', 'severity', 'title', 'eventClass', 'ack'] as const;

function timeOfDay(ts: number): string {
  // UTC time-of-day — deterministic (TZ-independent) for display and tests.
  return new Date(ts).toISOString().slice(11, 19);
}

export function createNotificationRowSource(center: NotificationCenter): NotificationRowSource {
  let severityFilter: NotificationSeverity | undefined;
  const listeners = new Set<() => void>();
  const notify = (): void => {
    for (const listener of listeners) {
      listener();
    }
  };
  // The store change drives the grid; setSeverityFilter also notifies (a re-filter is a re-render).
  const offCenter = center.onChange(notify);

  const filtered = (): readonly Notification[] =>
    severityFilter === undefined
      ? center.list()
      : center.list().filter((n) => n.severity === severityFilter);

  return {
    rows(): PanelRow[] {
      return filtered().map((n, index) => ({
        key: n.id,
        index,
        fields: {
          ts: timeOfDay(n.ts),
          severity: n.severity,
          title: n.title,
          eventClass: n.eventClass,
          ack: n.ack ? '✓' : '',
        },
      }));
    },
    total() {
      return filtered().length;
    },
    onChange(cb) {
      listeners.add(cb);
      return () => listeners.delete(cb);
    },
    setSeverityFilter(severity) {
      severityFilter = severity;
      notify();
    },
    dispose() {
      offCenter();
      listeners.clear();
    },
  };
}
