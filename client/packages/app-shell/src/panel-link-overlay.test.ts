import type { GridFilterClause } from '@soliscode/components';
import { describe, expect, it, vi } from 'vitest';

import { createPanelLinkOverlay } from './panel-link-overlay.js';

const clause = (value: string): GridFilterClause => ({
  column: 'symbol',
  op: 'eq',
  values: [value],
});

describe('createPanelLinkOverlay (#77 retain + replay)', () => {
  it('replays the retained overlay to a subscriber that registers after the push', () => {
    const overlay = createPanelLinkOverlay();
    overlay.applyFilter([clause('AAPL')]); // pushed before anyone is listening (retained-context race)

    const late = vi.fn();
    overlay.onApplyFilter(late);

    expect(late).toHaveBeenCalledTimes(1);
    expect(late).toHaveBeenCalledWith([clause('AAPL')]);
  });

  it('replays an explicit null-clear, but nothing when never applied', () => {
    const fresh = createPanelLinkOverlay();
    const neverApplied = vi.fn();
    fresh.onApplyFilter(neverApplied);
    expect(neverApplied).not.toHaveBeenCalled(); // "never applied" is distinct from a retained null

    const cleared = createPanelLinkOverlay();
    cleared.applyFilter([clause('AAPL')]);
    cleared.applyFilter(null); // unlink → the retained value is now the clear
    const late = vi.fn();
    cleared.onApplyFilter(late);
    expect(late).toHaveBeenCalledWith(null); // a late subscriber gets the clear, not a stale filter
  });

  it('still pushes live overlays to already-registered subscribers', () => {
    const overlay = createPanelLinkOverlay();
    const cb = vi.fn();
    overlay.onApplyFilter(cb);
    overlay.applyFilter([clause('MSFT')]);
    expect(cb).toHaveBeenCalledWith([clause('MSFT')]);
    const off = overlay.onApplyFilter(vi.fn());
    off();
    overlay.applyFilter(null);
    expect(cb).toHaveBeenLastCalledWith(null); // unsubscribe still works
  });
});
