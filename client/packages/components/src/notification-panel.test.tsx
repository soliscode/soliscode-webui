import type { NotificationSeverity } from '@soliscode/connection';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';

import { SolisGrid } from './grid.js';
import { createNotificationCenter, type Notification } from './notification-center.js';
import { NotificationPanel } from './notification-panel.js';

function server(id: string, severity: NotificationSeverity): Notification {
  return {
    id,
    severity,
    title: `T-${id}`,
    eventClass: 'evt',
    ts: 0,
    actions: [],
    origin: 'server',
  };
}

describe('NotificationPanel', () => {
  it('shows the unacked count and acks all from the toolbar', async () => {
    const center = createNotificationCenter();
    center.ingest(server('a', 'error'));
    center.ingest(server('b', 'warning'));
    render(<NotificationPanel center={center} />);

    const ackAll = await screen.findByRole('button', { name: /Ack all \(2\)/ });
    expect(ackAll).toBeEnabled();

    fireEvent.click(ackAll);

    await waitFor(() => {
      expect(screen.getByRole('button', { name: 'Ack all' })).toBeDisabled();
    });
    expect(Object.values(center.unackBySeverity()).reduce((s, n) => s + n, 0)).toBe(0);
  });

  it('renders a severity filter and a mounted grid host', () => {
    const center = createNotificationCenter();
    const { container } = render(<NotificationPanel center={center} />);
    expect(screen.getByLabelText('Severity filter')).toBeInTheDocument();
    // The grid mounts into its host (rows are virtualized — Playwright covers row rendering).
    expect(container.querySelector('.sc-notification-grid .sc-grid')).not.toBeNull();
  });

  it('re-reads the grid density row height when the theme changes (#91)', () => {
    const center = createNotificationCenter();
    const refresh = vi.spyOn(SolisGrid.prototype, 'refreshDensity');
    let emit: (() => void) | undefined;
    // A narrow theme source (ThemeEngine satisfies it): capture the density-change listener.
    const theme = {
      onChange: (listener: () => void) => {
        emit = listener;
        return () => {
          emit = undefined;
        };
      },
    };
    render(<NotificationPanel center={center} theme={theme} />);

    // Construction alone must not refresh; a theme (density) change must — the grid is no longer pinned to
    // a fixed height, so refreshDensity actually re-reads --sc-row-height (the wiring was absent pre-#91).
    expect(refresh).not.toHaveBeenCalled();
    emit?.();
    expect(refresh).toHaveBeenCalled();
    refresh.mockRestore();
  });
});
