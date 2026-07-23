import { Button, Select } from 'antd';
import { useEffect, useRef, useState, type ReactElement } from 'react';

import { SolisGrid } from './grid.js';
import {
  SEVERITIES,
  type Notification,
  type NotificationActionData,
  type NotificationCenter,
  type NotificationSeverity,
} from './notification-center.js';
import { createNotificationRowSource, NOTIFICATION_COLUMNS } from './notification-row-source.js';

/**
 * The framework notification panel (notification-center.md): a {@link SolisGrid} over a
 * {@link createNotificationRowSource} of the window's {@link NotificationCenter}, with a toolbar for
 * severity filtering and ack/ack-all. Clicking a row acks it and invokes its first action (e.g.
 * open-view) via {@link NotificationPanelProps.onAction}. The grid is the data-plane surface; the
 * toolbar is low-rate React. Registered as the builtin `view.sc-notifications` by the app shell.
 */
const COLUMN_TITLES: Record<string, string> = {
  ts: 'Time',
  severity: 'Severity',
  title: 'Title',
  eventClass: 'Event',
  ack: 'Ack',
};

/**
 * The subset of the ThemeEngine the panel needs: a change subscription so the grid re-reads its density
 * row height on a density switch (like the data grid — theme-engine.md). `ThemeEngine` satisfies it
 * structurally (its `onChange` ignores the extra axis arg). Optional so the panel still renders headless.
 */
export interface NotificationThemeSource {
  onChange(listener: () => void): () => void;
}

export interface NotificationPanelProps {
  center: NotificationCenter;
  onAction?: (action: NotificationActionData, notification: Notification) => void;
  theme?: NotificationThemeSource;
}

function totalUnack(center: NotificationCenter): number {
  return Object.values(center.unackBySeverity()).reduce((sum, n) => sum + n, 0);
}

export function NotificationPanel({
  center,
  onAction,
  theme,
}: NotificationPanelProps): ReactElement {
  const gridHost = useRef<HTMLDivElement>(null);
  const sourceRef = useRef<ReturnType<typeof createNotificationRowSource> | null>(null);
  // The active filter, in a ref so a recreated source (e.g. on a connection change) is re-seeded with it.
  const filterRef = useRef<'all' | NotificationSeverity>('all');
  const [unack, setUnack] = useState(() => totalUnack(center));
  const [filter, setFilter] = useState<'all' | NotificationSeverity>('all');

  useEffect(() => {
    const host = gridHost.current;
    if (!host) {
      return undefined;
    }
    const source = createNotificationRowSource(center);
    source.setSeverityFilter(filterRef.current === 'all' ? undefined : filterRef.current);
    sourceRef.current = source;
    const grid = new SolisGrid(host, source, {
      columns: NOTIFICATION_COLUMNS.map((id) => ({ id, title: COLUMN_TITLES[id] ?? id })),
      // No pinned rowHeight (#91): like the data grid, derive it from the density token (`--sc-row-height`)
      // so a density switch actually resizes this panel too. A pinned height marks the grid fixed and makes
      // refreshDensity() a no-op — the original #56 symptom, which had survived here.
      // Fixed newest-first order — no header sorting (avoids indicators that wouldn't reorder anything).
      sortable: false,
      // A row click runs the notification's primary action (e.g. open-view); acking is explicit (Ack all).
      onRowActivate: (key) => {
        const notification = center.list().find((n) => n.id === key);
        const action = notification?.actions[0];
        if (notification && action) {
          onAction?.(action, notification);
        }
      },
    });
    const recount = (): void => {
      setUnack(totalUnack(center));
    };
    const off = center.onChange(recount);
    recount(); // capture any change between the initial render and this subscription
    // Re-read the density row height on a theme change (#91). refreshDensity() no-ops unless the height
    // actually changed, so subscribing to every axis (not just density) is harmless.
    const offTheme = theme?.onChange(() => {
      grid.refreshDensity();
    });
    return () => {
      off();
      offTheme?.();
      source.dispose();
      grid.destroy();
      sourceRef.current = null;
    };
  }, [center, onAction, theme]);

  useEffect(() => {
    filterRef.current = filter;
    sourceRef.current?.setSeverityFilter(filter === 'all' ? undefined : filter);
  }, [filter]);

  return (
    <div
      className="sc-notification-panel"
      style={{ display: 'flex', flexDirection: 'column', height: '100%' }}
    >
      <div
        className="sc-notification-toolbar"
        style={{ display: 'flex', gap: 8, padding: 8, flex: 'none' }}
      >
        <Select<'all' | NotificationSeverity>
          size="small"
          value={filter}
          onChange={setFilter}
          style={{ minWidth: 140 }}
          aria-label="Severity filter"
          options={[
            { value: 'all', label: 'All severities' },
            ...SEVERITIES.map((severity) => ({ value: severity, label: severity })),
          ]}
        />
        <Button
          size="small"
          onClick={() => {
            center.ackAll();
          }}
          disabled={unack === 0}
        >
          {unack > 0 ? `Ack all (${String(unack)})` : 'Ack all'}
        </Button>
      </div>
      <div className="sc-notification-grid" ref={gridHost} style={{ flex: 1, minHeight: 0 }} />
    </div>
  );
}
