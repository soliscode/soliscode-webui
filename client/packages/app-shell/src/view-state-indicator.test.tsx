import { act, render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';

import { ViewStateIndicator } from './view-state-indicator.js';
import { createViewStateStore } from './view-state-store.js';

/**
 * The half this feature has never had. `TABLE_STATUS` was decoded by the worker and consumed by
 * nothing for the life of the protocol, at both ends — so the acceptance for this slice is not that
 * the state arrives, it is that a view renders it.
 */
describe('ViewStateIndicator (ADR-0035 §4)', () => {
  it('renders nothing when everything is fine', () => {
    const store = createViewStateStore();
    render(<ViewStateIndicator store={store} />);
    expect(screen.queryByTestId('view-state')).toBeNull();
  });

  it('shows the source health and the truncation as SEPARATE facts', () => {
    const store = createViewStateStore();
    store.set({
      health: 'stale',
      incomplete: true,
      data: { kind: 'known', incomplete: true, pending: false },
    });
    render(<ViewStateIndicator store={store} />);

    // Two different things: the data may be out of date, and there is more of it than you are being
    // shown. A reader who takes "partial" for "stale" scrolls looking for rows that are not missing.
    expect(screen.getByText('Stale')).toBeTruthy();
    expect(screen.getByText('Partial')).toBeTruthy();
  });

  it('repaints when the store changes under it', () => {
    const store = createViewStateStore();
    render(<ViewStateIndicator store={store} />);
    expect(screen.queryByTestId('view-state')).toBeNull();

    act(() => {
      store.set({
        health: 'error',
        incomplete: false,
        data: { kind: 'known', incomplete: false, pending: false },
      });
    });

    expect(screen.getByText('Source error')).toBeTruthy();
  });
});
