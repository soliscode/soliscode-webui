import { describe, expect, it, vi } from 'vitest';

import { createPanelSelection, type SelectionEvent } from './panel-selection.js';

describe('createPanelSelection', () => {
  it('report notifies onReport listeners and updates current (user-origin emit path)', () => {
    const sel = createPanelSelection();
    const reported = vi.fn();
    const applied = vi.fn();
    sel.onReport(reported);
    sel.onApply(applied);

    const event: SelectionEvent = { rowKey: 'AAPL' };
    sel.report(event);

    expect(reported).toHaveBeenCalledWith(event);
    expect(sel.current()).toEqual({ rowKey: 'AAPL' });
    // A user report must NOT fire onApply — the view's own selection isn't a link-origin one.
    expect(applied).not.toHaveBeenCalled();
  });

  it('applyLink notifies onApply listeners and updates current (link-origin, never re-reported)', () => {
    const sel = createPanelSelection();
    const reported = vi.fn();
    const applied = vi.fn();
    sel.onReport(reported);
    sel.onApply(applied);

    sel.applyLink({ rowKey: 'MSFT' });

    expect(applied).toHaveBeenCalledWith({ rowKey: 'MSFT' });
    expect(sel.current()).toEqual({ rowKey: 'MSFT' });
    // Loop safety: a link-origin selection must NOT flow back to the emit (onReport) path.
    expect(reported).not.toHaveBeenCalled();
  });

  it('unsubscribe stops delivery', () => {
    const sel = createPanelSelection();
    const applied = vi.fn();
    const off = sel.onApply(applied);
    off();
    sel.applyLink({ rowKey: 'AAPL' });
    expect(applied).not.toHaveBeenCalled();
  });

  it('current() is undefined until the first selection', () => {
    expect(createPanelSelection().current()).toBeUndefined();
  });
});
