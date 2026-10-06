import type { PanelRow } from '@soliscode/connection';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import type { HeaderRow } from './column-model.js';
import type { GridFilter } from './grid-filter.js';

import { UI_FONT_FAMILY } from '@soliscode/theme';

import { pushEscapeLayer } from './escape-layers.js';
import {
  SolisGrid,
  computeRange,
  flashDirection,
  type GridRowSource,
  type GridVisibility,
  type GridColumn,
  type SolisGridOptions,
} from './grid.js';
import { COLUMN_TYPE } from './value-format.js';

function emptySource(): GridRowSource {
  return { rows: () => [], total: () => 0, onChange: () => () => undefined };
}

describe('computeRange', () => {
  it('windows the visible rows with overscan, clamped to bounds', () => {
    // 600px tall, 24px rows → 25 visible; scrolled to row 100; overscan 8.
    const range = computeRange(100 * 24, 600, 24, 8, 10_000);
    expect(range.first).toBe(92); // 100 - 8
    expect(range.last).toBe(132); // 100 + 25 - 1 + 8
  });

  it('clamps to the start and end of the table', () => {
    expect(computeRange(0, 480, 24, 8, 10_000).first).toBe(0);
    const end = computeRange(9_999 * 24, 480, 24, 8, 10_000);
    expect(end.last).toBe(9_999);
  });

  it('returns an empty range for an empty table', () => {
    expect(computeRange(0, 480, 24, 8, 0)).toEqual({ first: 0, last: 0 });
  });

  it('clamps a stale scroll position after the table shrinks', () => {
    // scrolled far down, but the table is now only 10 rows — must clamp, not emit a huge range.
    const range = computeRange(100 * 24, 480, 24, 8, 10);
    expect(range.first).toBe(9);
    expect(range.last).toBe(9);
  });
});

describe('flashDirection', () => {
  it('flags numeric increases and decreases', () => {
    expect(flashDirection('100.00', '100.50')).toBe('up');
    expect(flashDirection(5, 4)).toBe('down');
  });

  it('returns null when unchanged, first-seen, or non-numeric', () => {
    expect(flashDirection('100.00', '100.00')).toBeNull();
    expect(flashDirection(undefined, '100.00')).toBeNull();
    expect(flashDirection('AAPL', 'MSFT')).toBeNull();
  });

  it('does not flash coercible non-numbers like booleans', () => {
    expect(flashDirection(true, false)).toBeNull();
    expect(flashDirection('', '5')).toBeNull();
  });
});

describe('SolisGrid density', () => {
  afterEach(() => {
    document.documentElement.style.removeProperty('--sc-row-height');
  });

  const ROWS: PanelRow[] = [
    { index: 0, key: 'r0', fields: { a: '0' } },
    { index: 1, key: 'r1', fields: { a: '1' } },
  ];
  const rowSource = (): GridRowSource => ({
    rows: () => ROWS,
    total: () => ROWS.length,
    onChange: () => () => undefined,
  });
  const rowHeights = (container: HTMLElement): string[] =>
    [...container.querySelectorAll<HTMLElement>('.sc-grid-body .sc-row')].map(
      (el) => el.style.height
    );

  it('sizes the spacer AND the row elements from --sc-row-height, re-reading on refreshDensity', () => {
    document.documentElement.style.setProperty('--sc-row-height', '40px');
    const container = document.createElement('div');
    document.body.appendChild(container); // attached so ownerDocument/defaultView resolve
    const grid = new SolisGrid(container, rowSource(), { columns: [{ id: 'a', title: 'A' }] });

    const spacer = container.querySelector<HTMLElement>('.sc-grid-spacer');
    expect(spacer?.style.height).toBe('80px'); // 2 rows x 40px (density token)
    expect(rowHeights(container)).toEqual(['40px', '40px']); // the row boxes too, not just the spacer

    // A density switch updates the token; refreshDensity re-reads + re-lays-out (spacer + rows).
    document.documentElement.style.setProperty('--sc-row-height', '22px');
    grid.refreshDensity();
    expect(spacer?.style.height).toBe('44px'); // 2 x 22
    expect(rowHeights(container)).toEqual(['22px', '22px']);

    grid.destroy();
    container.remove();
  });

  it('an explicit rowHeight option pins the height (density does not override it)', () => {
    document.documentElement.style.setProperty('--sc-row-height', '40px');
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      rowHeight: 24,
    });

    expect(rowHeights(container)).toEqual(['24px', '24px']); // fixed 24, ignores the 40px density token

    document.documentElement.style.setProperty('--sc-row-height', '60px');
    grid.refreshDensity();
    expect(rowHeights(container)).toEqual(['24px', '24px']); // no-op when pinned

    grid.destroy();
    container.remove();
  });

  it('falls back to a default row height when no density token is set', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), { columns: [{ id: 'a', title: 'A' }] });
    expect(rowHeights(container)).toEqual(['24px', '24px']); // default fallback
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid selection (panel linking, ADR-0016)', () => {
  const ROWS: PanelRow[] = [
    { index: 0, key: 'r0', fields: { a: 'AAPL' } },
    { index: 1, key: 'r1', fields: { a: 'MSFT' } },
  ];
  const rowSource = (): GridRowSource => ({
    rows: () => ROWS,
    total: () => ROWS.length,
    onChange: () => () => undefined,
  });
  const isSelected = (container: HTMLElement, key: string): boolean =>
    container.querySelector(`.sc-row[data-key="${key}"]`)?.classList.contains('sc-selected') ??
    false;

  it('reports a user row selection via onSelectionChange and marks the row selected', () => {
    const onSelectionChange = vi.fn();
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
      onSelectionChange,
    });

    const cell = container.querySelector<HTMLElement>(
      '.sc-row[data-key="r0"] .sc-cell[data-col="a"]'
    );
    cell?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));

    expect(onSelectionChange).toHaveBeenCalledTimes(1);
    expect(onSelectionChange).toHaveBeenCalledWith('r0', expect.objectContaining({ key: 'r0' }));
    expect(isSelected(container, 'r0')).toBe(true);

    grid.destroy();
    container.remove();
  });

  it('emits the full selection set via onSelectionSetChange for user AND link selections (ADR-0019)', () => {
    const onSelectionSetChange = vi.fn();
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
      onSelectionSetChange,
    });

    // A user click reports the full set (here one row).
    container
      .querySelector<HTMLElement>('.sc-row[data-key="r0"] .sc-cell[data-col="a"]')
      ?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(onSelectionSetChange).toHaveBeenLastCalledWith({
      keys: ['r0'],
      rows: [expect.objectContaining({ key: 'r0' })],
    });

    // A link-origin selection ALSO feeds the enablement set (unlike onSelectionChange, which stays quiet).
    grid.applyLinkSelection('r1');
    expect(onSelectionSetChange).toHaveBeenLastCalledWith({
      keys: ['r1'],
      rows: [expect.objectContaining({ key: 'r1' })],
    });
    const calls = onSelectionSetChange.mock.calls.length;

    // Re-applying the SAME selection set does not re-emit (stays off the data-plane hot path).
    grid.applyLinkSelection('r1');
    expect(onSelectionSetChange).toHaveBeenCalledTimes(calls);

    grid.destroy();
    container.remove();
  });

  it('opens a row context menu on right-click, selecting the row without re-broadcasting (ADR-0019 B4b)', () => {
    const onRowContextMenu = vi.fn();
    const onSelectionChange = vi.fn();
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
      onRowContextMenu,
      onSelectionChange,
    });

    const cell = container.querySelector<HTMLElement>(
      '.sc-row[data-key="r0"] .sc-cell[data-col="a"]'
    );
    const event = new MouseEvent('contextmenu', {
      bubbles: true,
      cancelable: true,
      clientX: 40,
      clientY: 60,
    });
    cell?.dispatchEvent(event);

    expect(onRowContextMenu).toHaveBeenCalledWith(
      'r0',
      expect.objectContaining({ key: 'r0' }),
      40,
      60
    );
    expect(event.defaultPrevented).toBe(true); // suppresses the native menu
    expect(isSelected(container, 'r0')).toBe(true); // right-click selected the row
    expect(onSelectionChange).not.toHaveBeenCalled(); // never re-broadcasts to panel linking

    grid.destroy();
    container.remove();
  });

  it('keeps an existing multi-selection when right-clicking a row that is already selected (bulk intent)', () => {
    const onRowContextMenu = vi.fn();
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
      onRowContextMenu,
    });
    const cellOf = (key: string): HTMLElement | null =>
      container.querySelector<HTMLElement>(`.sc-row[data-key="${key}"] .sc-cell`);
    cellOf('r0')?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 }));
    cellOf('r1')?.dispatchEvent(
      new MouseEvent('mousedown', { bubbles: true, button: 0, ctrlKey: true })
    );
    expect(isSelected(container, 'r0')).toBe(true);
    expect(isSelected(container, 'r1')).toBe(true);

    // Right-click an already-selected row → the multi-set is preserved (a bulk action reads it).
    cellOf('r1')?.dispatchEvent(
      new MouseEvent('contextmenu', { bubbles: true, clientX: 0, clientY: 0 })
    );
    expect(isSelected(container, 'r0')).toBe(true);
    expect(isSelected(container, 'r1')).toBe(true);
    expect(onRowContextMenu).toHaveBeenCalledWith('r1', expect.anything(), 0, 0);

    grid.destroy();
    container.remove();
  });

  it('applyLinkSelection selects the row WITHOUT firing onSelectionChange (loop safety)', () => {
    const onSelectionChange = vi.fn();
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
      onSelectionChange,
    });

    grid.applyLinkSelection('r1');

    expect(isSelected(container, 'r1')).toBe(true);
    // A reaction-applied (link-origin) selection must never re-broadcast.
    expect(onSelectionChange).not.toHaveBeenCalled();

    grid.destroy();
    container.remove();
  });

  it('applyLinkSelectionByField selects EVERY row whose field matches, without re-broadcasting', () => {
    const onSelectionChange = vi.fn();
    // A blotter keyed by order id, linked on `symbol`: two orders share a symbol.
    const orders: PanelRow[] = [
      { index: 0, key: 'ORD-1', fields: { symbol: 'AAPL' } },
      { index: 1, key: 'ORD-2', fields: { symbol: 'MSFT' } },
      { index: 2, key: 'ORD-3', fields: { symbol: 'AAPL' } },
    ];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(
      container,
      { rows: () => orders, total: () => orders.length, onChange: () => () => undefined },
      {
        columns: [{ id: 'symbol', title: 'Symbol' }],
        selectionMode: 'multiple',
        keyboardNavigation: true,
        onSelectionChange,
      }
    );

    // Highlighting AAPL selects BOTH AAPL orders (not the key, the field).
    grid.applyLinkSelectionByField('symbol', 'AAPL');
    expect(isSelected(container, 'ORD-1')).toBe(true);
    expect(isSelected(container, 'ORD-3')).toBe(true);
    expect(isSelected(container, 'ORD-2')).toBe(false);
    expect(onSelectionChange).not.toHaveBeenCalled(); // link-origin: never re-broadcast

    // A re-point replaces the prior highlight; a no-match clears it.
    grid.applyLinkSelectionByField('symbol', 'MSFT');
    expect(isSelected(container, 'ORD-2')).toBe(true);
    expect(isSelected(container, 'ORD-1')).toBe(false);
    grid.applyLinkSelectionByField('symbol', 'NOPE');
    expect(isSelected(container, 'ORD-2')).toBe(false);

    grid.destroy();
    container.remove();
  });

  // Drag-select (issue #53): a plain press begins a drag; dragging over rows extends the range.
  const dragGrid = (): {
    container: HTMLElement;
    grid: SolisGrid;
    onSelectionChange: ReturnType<typeof vi.fn>;
  } => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const onSelectionChange = vi.fn();
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
      onSelectionChange,
    });
    return { container, grid, onSelectionChange };
  };
  const cellOf = (container: HTMLElement, key: string): HTMLElement | null =>
    container.querySelector<HTMLElement>(`.sc-row[data-key="${key}"] .sc-cell[data-col="a"]`);

  it('drag-select extends the range from the pressed row to the dragged-over row', () => {
    const { container, grid, onSelectionChange } = dragGrid();
    cellOf(container, 'r0')?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(isSelected(container, 'r0')).toBe(true);

    cellOf(container, 'r1')?.dispatchEvent(new MouseEvent('mousemove', { bubbles: true }));
    expect(isSelected(container, 'r0')).toBe(true);
    expect(isSelected(container, 'r1')).toBe(true); // range extended live by the drag

    document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));
    // The drag moved to a new row → the range lead is broadcast (like a shift-click's target).
    expect(onSelectionChange).toHaveBeenLastCalledWith(
      'r1',
      expect.objectContaining({ key: 'r1' })
    );
    grid.destroy();
    container.remove();
  });

  it('a press with no drag selects only that row and leaves no live drag listeners', () => {
    const { container, grid } = dragGrid();
    cellOf(container, 'r0')?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true })); // release without moving
    expect(isSelected(container, 'r0')).toBe(true);
    expect(isSelected(container, 'r1')).toBe(false);

    // A stray mousemove after release must not extend anything (the drag listeners were removed).
    cellOf(container, 'r1')?.dispatchEvent(new MouseEvent('mousemove', { bubbles: true }));
    expect(isSelected(container, 'r1')).toBe(false);
    grid.destroy();
    container.remove();
  });

  it('a drag that passes over an unrelated (out-of-grid) data-key element ignores it', () => {
    const { container, grid, onSelectionChange } = dragGrid();
    cellOf(container, 'r0')?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));

    // Another element with a row-like data-key that does NOT belong to this grid (e.g. a sibling grid).
    const outsider = document.createElement('div');
    outsider.className = 'sc-row';
    outsider.dataset['key'] = 'external';
    document.body.appendChild(outsider);
    outsider.dispatchEvent(new MouseEvent('mousemove', { bubbles: true }));
    document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));

    expect(isSelected(container, 'r0')).toBe(true); // only the pressed row
    expect(isSelected(container, 'r1')).toBe(false);
    // No drag onto a real row of this grid ⇒ the anchor emit stands; no external key is broadcast.
    expect(onSelectionChange).toHaveBeenLastCalledWith(
      'r0',
      expect.objectContaining({ key: 'r0' })
    );
    outsider.remove();
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid range selection across an unloaded anchor (#53 slice 2)', () => {
  const flush = (): Promise<void> =>
    new Promise<void>((resolve) => {
      setTimeout(resolve, 0);
    });

  // Click an anchor, then drop it out of the loaded window so a subsequent Shift-click takes the
  // off-window RANGE path (the store reports 1000 total rows but loads only a slice).
  const offWindowShiftRange = (
    onRange: SolisGridOptions['onRange'],
    onRangeTooLarge?: SolisGridOptions['onRangeTooLarge'],
    extra?: Partial<SolisGridOptions>
  ): {
    container: HTMLElement;
    grid: SolisGrid;
    onSelectionSetChange: ReturnType<typeof vi.fn>;
  } => {
    let loaded: PanelRow[] = [
      { index: 0, key: 'r0', fields: { a: 'AAPL' } },
      { index: 1, key: 'r1', fields: { a: 'MSFT' } },
      { index: 2, key: 'r2', fields: { a: 'TSLA' } },
    ];
    const onSelectionSetChange = vi.fn();
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(
      container,
      { rows: () => loaded, total: () => 1000, onChange: () => () => undefined },
      {
        columns: [{ id: 'a', title: 'A' }],
        selectionMode: 'multiple',
        keyboardNavigation: true,
        onRange,
        onRangeTooLarge,
        onSelectionSetChange,
        ...extra,
      }
    );
    const cell = (key: string): HTMLElement | null =>
      container.querySelector<HTMLElement>(`.sc-row[data-key="${key}"] .sc-cell`);
    cell('r0')?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 })); // anchor = r0
    loaded = [{ index: 2, key: 'r2', fields: { a: 'TSLA' } }]; // r0 scrolled out; r2 stays as the target
    cell('r2')?.dispatchEvent(
      new MouseEvent('mousedown', { bubbles: true, button: 0, shiftKey: true }) // off-window Shift range
    );
    return { container, grid, onSelectionSetChange };
  };

  it('replaces the selection with the server-returned span keys', async () => {
    const onRange = vi.fn(() =>
      Promise.resolve({ resolved: true, keys: ['r0', 'r1', 'r2'], truncated: false, spanCount: 3 })
    );
    const { container, grid, onSelectionSetChange } = offWindowShiftRange(onRange);
    expect(onRange).toHaveBeenCalledWith('r0', 'r2');
    await flush();
    expect(onSelectionSetChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ keys: ['r0', 'r1', 'r2'] })
    );
    grid.destroy();
    container.remove();
  });

  it('does not partial-select a truncated range: single-selects the target + reports the span', async () => {
    const onRange = vi.fn(() =>
      Promise.resolve({ resolved: true, keys: [], truncated: true, spanCount: 12345 })
    );
    const onRangeTooLarge = vi.fn();
    const { container, grid, onSelectionSetChange } = offWindowShiftRange(onRange, onRangeTooLarge);
    await flush();
    expect(onRangeTooLarge).toHaveBeenCalledWith(12345);
    expect(onSelectionSetChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ keys: ['r2'] })
    );
    grid.destroy();
    container.remove();
  });

  it('drops a superseded off-window range reply (a later gesture wins)', async () => {
    type RangeReply = { resolved: boolean; keys: string[]; truncated: boolean; spanCount: number };
    const resolvers: ((r: RangeReply) => void)[] = [];
    const onRange = vi.fn(() => new Promise<RangeReply>((r) => resolvers.push(r)));
    const { container, grid, onSelectionSetChange } = offWindowShiftRange(onRange);
    // A new gesture supersedes the in-flight range: single-select r2 (bumps the selection token).
    container
      .querySelector<HTMLElement>('.sc-row[data-key="r2"] .sc-cell')
      ?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 }));
    resolvers[0]?.({ resolved: true, keys: ['r0', 'r1', 'r2'], truncated: false, spanCount: 3 });
    await flush();
    expect(onSelectionSetChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ keys: ['r2'] })
    );
    grid.destroy();
    container.remove();
  });

  it('a row context menu supersedes an in-flight off-window range', async () => {
    type RangeReply = { resolved: boolean; keys: string[]; truncated: boolean; spanCount: number };
    const resolvers: ((r: RangeReply) => void)[] = [];
    const onRange = vi.fn(() => new Promise<RangeReply>((r) => resolvers.push(r)));
    const { container, grid, onSelectionSetChange } = offWindowShiftRange(onRange, undefined, {
      onRowContextMenu: vi.fn(),
    });
    // Right-click r2 → opens the row menu, which finalizes the selection intent (bumps the token).
    container
      .querySelector<HTMLElement>('.sc-row[data-key="r2"] .sc-cell')
      ?.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, clientX: 0, clientY: 0 }));
    // The stale range reply arrives — it must NOT overwrite the context-menu selection.
    resolvers[0]?.({ resolved: true, keys: ['r0', 'r1', 'r2'], truncated: false, spanCount: 3 });
    await flush();
    expect(onSelectionSetChange).toHaveBeenLastCalledWith(
      expect.objectContaining({ keys: ['r2'] })
    );
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid type-ahead (loaded rows, issue #53)', () => {
  const NAMES: PanelRow[] = [
    { index: 0, key: 'r0', fields: { a: 'Apple' } },
    { index: 1, key: 'r1', fields: { a: 'Microsoft' } },
    { index: 2, key: 'r2', fields: { a: 'Meta' } },
  ];
  const typeaheadGrid = (): {
    container: HTMLElement;
    grid: SolisGrid;
    root: HTMLElement | null;
  } => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(
      container,
      { rows: () => NAMES, total: () => NAMES.length, onChange: () => () => undefined },
      { columns: [{ id: 'a', title: 'A' }], keyboardNavigation: true }
    );
    const root = container.querySelector<HTMLElement>('.sc-grid');
    root?.focus();
    return { container, grid, root };
  };
  const type = (root: HTMLElement | null, key: string): void => {
    root?.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }));
  };
  const focusedKey = (container: HTMLElement): string | undefined =>
    container.querySelector<HTMLElement>('.sc-cell.sc-focus')?.closest<HTMLElement>('[data-key]')
      ?.dataset['key'];

  it('jumps focus to the first loaded row whose column matches the typed prefix', () => {
    const { container, grid, root } = typeaheadGrid();
    type(root, 'M'); // the first row starting with 'm' → Microsoft (r1)
    expect(focusedKey(container)).toBe('r1');
    grid.destroy();
    container.remove();
  });

  it('accumulates a multi-character prefix to narrow the match', () => {
    const { container, grid, root } = typeaheadGrid();
    type(root, 'M');
    type(root, 'e'); // 'me' → Meta (r2), not Microsoft
    expect(focusedKey(container)).toBe('r2');
    grid.destroy();
    container.remove();
  });

  it('repeating a single character cycles through the matches', () => {
    const { container, grid, root } = typeaheadGrid();
    type(root, 'M');
    expect(focusedKey(container)).toBe('r1'); // Microsoft
    type(root, 'M');
    expect(focusedKey(container)).toBe('r2'); // cycles to Meta
    type(root, 'M');
    expect(focusedKey(container)).toBe('r1'); // wraps back to Microsoft
    grid.destroy();
    container.remove();
  });

  it('matches case-sensitively on the raw value (a lower-case key does not match)', () => {
    const { container, grid, root } = typeaheadGrid();
    const before = focusedKey(container);
    type(root, 'm'); // lower-case 'm' matches neither 'Microsoft' nor 'Meta' — case-sensitive raw (#53)
    expect(focusedKey(container)).toBe(before); // focus unchanged (the loaded scan found nothing)
    grid.destroy();
    container.remove();
  });

  // A grid whose store reports more rows than it has loaded, plus an onLocate the test controls, so the
  // off-window LOCATE fallback (#53) can be exercised.
  const locatingGrid = (
    onLocate: SolisGridOptions['onLocate']
  ): { container: HTMLElement; grid: SolisGrid; root: HTMLElement | null } => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(
      container,
      { rows: () => NAMES, total: () => 1000, onChange: () => () => undefined },
      { columns: [{ id: 'a', title: 'A' }], keyboardNavigation: true, onLocate }
    );
    const root = container.querySelector<HTMLElement>('.sc-grid');
    root?.focus();
    return { container, grid, root };
  };
  const flush = (): Promise<void> =>
    new Promise<void>((resolve) => {
      setTimeout(resolve, 0);
    });

  it('falls back to a server LOCATE and focuses the located row BY KEY (not the returned index)', async () => {
    // The reply's index (999) is deliberately NOT r2's loaded index (2): focus must bind by the stable
    // KEY, so a reorder between request and reply can't focus whatever row drifted into index 999 (#53).
    const onLocate = vi.fn(() => Promise.resolve({ found: true, index: 999, key: 'r2' }));
    const { container, grid, root } = locatingGrid(onLocate);
    type(root, 'Z'); // matches none of Apple/Microsoft/Meta in the loaded window
    // The primary sort column defaults to the first column; anchor 0, forward, raw prefix 'Z'.
    expect(onLocate).toHaveBeenCalledWith('Z', 'a', 0, true);
    await flush();
    expect(focusedKey(container)).toBe('r2'); // focused by key, ignoring the mismatched index
    grid.destroy();
    container.remove();
  });

  it('drops a superseded LOCATE reply and applies only the latest keystroke’s', async () => {
    const resolvers: ((r: { found: boolean; index: number; key: string }) => void)[] = [];
    const onLocate = vi.fn(
      () => new Promise<{ found: boolean; index: number; key: string }>((r) => resolvers.push(r))
    );
    const { container, grid, root } = locatingGrid(onLocate);
    type(root, 'Z'); // locate #1 issued (a miss)
    type(root, 'Y'); // extends to 'ZY' (also a miss) — supersedes #1
    // Resolve the FIRST (now stale) reply late: it must NOT move focus.
    resolvers[0]?.({ found: true, index: 0, key: 'r2' });
    await flush();
    expect(focusedKey(container)).not.toBe('r2');
    // The latest keystroke’s reply DOES apply.
    resolvers[1]?.({ found: true, index: 0, key: 'r1' });
    await flush();
    expect(focusedKey(container)).toBe('r1');
    grid.destroy();
    container.remove();
  });

  it('does not call the server LOCATE when a loaded row matches', () => {
    const onLocate = vi.fn(() => Promise.resolve({ found: false, index: 0, key: '' }));
    const { container, grid, root } = locatingGrid(onLocate);
    type(root, 'M'); // Microsoft matches in the loaded window — no server round-trip
    expect(focusedKey(container)).toBe('r1');
    expect(onLocate).not.toHaveBeenCalled();
    grid.destroy();
    container.remove();
  });

  it('leaves focus put when the server LOCATE finds nothing', async () => {
    const onLocate = vi.fn(() => Promise.resolve({ found: false, index: 0, key: '' }));
    const { container, grid, root } = locatingGrid(onLocate);
    const before = focusedKey(container);
    type(root, 'Z');
    await flush();
    expect(focusedKey(container)).toBe(before);
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid selection copy cache (off-window, issue #53)', () => {
  const R = (index: number, key: string, a: string): PanelRow => ({ index, key, fields: { a } });
  const controllable = (
    initial: PanelRow[]
  ): { source: GridRowSource; set: (rows: PanelRow[]) => void } => {
    let rows = initial;
    let notify: () => void = () => undefined;
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        notify = cb;
        return () => undefined;
      },
    };
    return {
      source,
      set: (next) => {
        rows = next;
        notify();
      },
    };
  };
  const copyTsv = (root: HTMLElement | null): string | undefined => {
    let captured: string | undefined;
    const event = new Event('copy', { bubbles: true, cancelable: true });
    Object.defineProperty(event, 'clipboardData', {
      value: {
        setData: (_type: string, data: string) => {
          captured = data;
        },
      },
    });
    root?.dispatchEvent(event);
    return captured;
  };
  const build = (
    initial: PanelRow[]
  ): {
    container: HTMLElement;
    grid: SolisGrid;
    root: HTMLElement | null;
    set: (rows: PanelRow[]) => void;
  } => {
    const { source, set } = controllable(initial);
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, source, {
      columns: [{ id: 'a', title: 'A' }],
      selectionMode: 'multiple',
      keyboardNavigation: true,
    });
    const root = container.querySelector<HTMLElement>('.sc-grid');
    root?.focus();
    return { container, grid, root, set };
  };
  const click = (container: HTMLElement, key: string, opts: MouseEventInit = {}): void => {
    container
      .querySelector<HTMLElement>(`.sc-row[data-key="${key}"] .sc-cell[data-col="a"]`)
      ?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, ...opts }));
    document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true })); // end any armed drag cleanly
  };

  it('copy still includes a selected row after it scrolls out of the loaded window', () => {
    const { container, grid, root, set } = build([R(0, 'r0', 'AAPL'), R(1, 'r1', 'MSFT')]);
    click(container, 'r1');
    root?.focus();
    expect(copyTsv(root)).toContain('MSFT'); // sanity: loaded + selected is copied

    set([R(0, 'r0', 'AAPL')]); // r1 scrolls out of the loaded window
    expect(copyTsv(root)).toContain('MSFT'); // still copied, from the by-value snapshot cache
    grid.destroy();
    container.remove();
  });

  it('copies the freshest value of a still-loaded selected row (loaded row preferred)', () => {
    const { container, grid, root, set } = build([R(0, 'r0', 'AAPL')]);
    click(container, 'r0');
    root?.focus();
    set([R(0, 'r0', 'ZZZZ')]); // the selected row's value updates in place
    const tsv = copyTsv(root);
    expect(tsv).toContain('ZZZZ'); // fresh loaded row wins over the older snapshot
    expect(tsv).not.toContain('AAPL');
    grid.destroy();
    container.remove();
  });

  it('does not fall back to the focused row when a nonempty selection resolves to nothing', () => {
    const { container, grid, root } = build([R(0, 'r0', 'AAPL')]);
    click(container, 'r0'); // selects + focuses r0
    root?.focus();
    grid.applyLinkSelection('ghost'); // replaces the selection with a key never loaded/observed here
    const tsv = copyTsv(root);
    expect(tsv === undefined || tsv === '').toBe(true); // empty, NOT the focused r0
    grid.destroy();
    container.remove();
  });

  it('evicts a deselected row so it is not copied after it scrolls out', () => {
    const { container, grid, root, set } = build([R(0, 'r0', 'AAPL'), R(1, 'r1', 'MSFT')]);
    click(container, 'r0'); // select r0
    click(container, 'r1', { ctrlKey: true }); // add r1
    click(container, 'r1', { ctrlKey: true }); // remove r1 → evicted from the cache (reconcile is sync)
    root?.focus();
    set([R(0, 'r0', 'AAPL')]); // r1 scrolls out

    const tsv = copyTsv(root);
    expect(tsv).toContain('AAPL'); // r0 still selected + loaded
    expect(tsv).not.toContain('MSFT'); // r1 was deselected before scrolling out → not copied
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid visibility gating (issue #55)', () => {
  const R = (index: number, key: string, a: string): PanelRow => ({ index, key, fields: { a } });
  const controllable = (
    initial: PanelRow[]
  ): { source: GridRowSource; set: (rows: PanelRow[]) => void } => {
    let rows = initial;
    let notify: () => void = () => undefined;
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        notify = cb;
        return () => undefined;
      },
    };
    return {
      source,
      set: (next) => {
        rows = next;
        notify();
      },
    };
  };
  const fakeVisibility = (
    initial: boolean
  ): { visibility: GridVisibility; set: (visible: boolean) => void } => {
    let visible = initial;
    const listeners = new Set<(v: boolean) => void>();
    return {
      visibility: {
        get visible() {
          return visible;
        },
        onChange: (cb: (v: boolean) => void) => {
          listeners.add(cb);
          return () => listeners.delete(cb);
        },
      },
      set: (v) => {
        visible = v;
        for (const cb of listeners) {
          cb(v);
        }
      },
    };
  };
  const cellText = (container: HTMLElement): string | null | undefined =>
    container.querySelector<HTMLElement>('.sc-row[data-key="r0"] .sc-cell[data-col="a"]')
      ?.textContent;

  it('skips the DOM render while hidden, then catches up in one render on re-show', () => {
    const { source, set: setRows } = controllable([R(0, 'r0', 'AAPL')]);
    const { visibility, set: setVisible } = fakeVisibility(false); // mounted hidden
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, source, {
      columns: [{ id: 'a', title: 'A' }],
      visibility,
    });

    expect(cellText(container)).toContain('AAPL'); // the initial mount render still runs once

    setRows([R(0, 'r0', 'ZZZZ')]); // the value changes while hidden
    expect(cellText(container)).toContain('AAPL'); // render skipped → the DOM is stale

    setVisible(true); // re-show → one catch-up render
    expect(cellText(container)).toContain('ZZZZ');
    grid.destroy();
    container.remove();
  });

  it('renders store changes immediately while visible', () => {
    const { source, set: setRows } = controllable([R(0, 'r0', 'AAPL')]);
    const { visibility } = fakeVisibility(true);
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, source, {
      columns: [{ id: 'a', title: 'A' }],
      visibility,
    });

    setRows([R(0, 'r0', 'ZZZZ')]);
    expect(cellText(container)).toContain('ZZZZ');
    grid.destroy();
    container.remove();
  });

  it('always renders when no visibility signal is provided', () => {
    const { source, set: setRows } = controllable([R(0, 'r0', 'AAPL')]);
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, source, { columns: [{ id: 'a', title: 'A' }] });

    setRows([R(0, 'r0', 'ZZZZ')]);
    expect(cellText(container)).toContain('ZZZZ');
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid header', () => {
  it('renders a flat single-row header when no groups are given', () => {
    const container = document.createElement('div');
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A' },
        { id: 'b', title: 'B' },
      ],
    });
    const header = container.querySelector('.sc-grid-header');
    expect(header?.classList.contains('sc-grid-header-grouped')).toBe(false);
    expect(
      [...container.querySelectorAll('.sc-grid-header .sc-cell')].map((c) => c.textContent)
    ).toEqual(['A', 'B']);
    grid.destroy();
  });

  it('renders a grouped two-row header with group spans and sortable leaf cells', () => {
    const container = document.createElement('div');
    const headerRows: HeaderRow[] = [
      [
        { id: 'symbol', title: 'Symbol', leafIds: ['symbol'], colSpan: 1, rowSpan: 2 },
        { id: 'group:g0', title: 'Quote', leafIds: ['bid', 'ask'], colSpan: 2, rowSpan: 1 },
      ],
      [
        { id: 'bid', title: 'Bid', leafIds: ['bid'], colSpan: 1, rowSpan: 1 },
        { id: 'ask', title: 'Ask', leafIds: ['ask'], colSpan: 1, rowSpan: 1 },
      ],
    ];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'symbol', title: 'Symbol' },
        { id: 'bid', title: 'Bid' },
        { id: 'ask', title: 'Ask' },
      ],
      headerRows,
    });

    const header = container.querySelector('.sc-grid-header');
    expect(header?.classList.contains('sc-grid-header-grouped')).toBe(true);

    const group = container.querySelector<HTMLElement>('.sc-group-cell');
    expect(group?.textContent).toBe('Quote');
    expect(group?.style.gridColumn).toBe('2 / span 2'); // spans bid (col 2) + ask (col 3)

    // The ungrouped column spans both rows; grouped leaves sit in the second row and remain sortable.
    const symbol = container.querySelector<HTMLElement>('[data-col="symbol"]');
    expect(symbol?.style.gridRow).toBe('1 / span 2');
    const bid = container.querySelector<HTMLElement>('[data-col="bid"]');
    expect(bid?.style.gridRow).toBe('2 / span 1');
    grid.destroy();
  });

  it('classifies a leaf whose id collides with the group-key format as a leaf, not a group label', () => {
    const container = document.createElement('div');
    const headerRows: HeaderRow[] = [
      [
        { id: 'group:g0', title: 'Trick', leafIds: ['group:g0'], colSpan: 1, rowSpan: 2 }, // a column literally named group:g0
        { id: 'group:g1', title: 'Quote', leafIds: ['bid', 'ask'], colSpan: 2, rowSpan: 1 },
      ],
      [
        { id: 'bid', title: 'Bid', leafIds: ['bid'], colSpan: 1, rowSpan: 1 },
        { id: 'ask', title: 'Ask', leafIds: ['ask'], colSpan: 1, rowSpan: 1 },
      ],
    ];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'group:g0', title: 'Trick' },
        { id: 'bid', title: 'Bid' },
        { id: 'ask', title: 'Ask' },
      ],
      headerRows,
    });
    // The collision-named column is a sortable leaf (has data-col), not a group label.
    const leaf = container.querySelector<HTMLElement>('[data-col="group:g0"]');
    expect(leaf).not.toBeNull();
    expect(leaf?.classList.contains('sc-group-cell')).toBe(false);
    // Only the real group is rendered as a group label.
    expect([...container.querySelectorAll('.sc-group-cell')].map((c) => c.textContent)).toEqual([
      'Quote',
    ]);
    grid.destroy();
  });
});

describe('SolisGrid column resize', () => {
  it('adds resize handles only when onColumnResize is provided', () => {
    const container = document.createElement('div');
    const noResize = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A' }],
    });
    expect(container.querySelector('.sc-resize-handle')).toBeNull();
    noResize.destroy();

    const container2 = document.createElement('div');
    const resizable = new SolisGrid(container2, emptySource(), {
      columns: [{ id: 'a', title: 'A' }],
      onColumnResize: () => undefined,
    });
    expect(container2.querySelector('.sc-resize-handle')).not.toBeNull();
    resizable.destroy();
  });

  it('updates the column width live during a drag and fires onColumnResize once on release', () => {
    const container = document.createElement('div');
    const resized: Array<{ id: string; width: number }> = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A', width: 100 },
        { id: 'b', title: 'B', width: 100 },
      ],
      onColumnResize: (id, width) => resized.push({ id, width }),
    });

    const handle = container.querySelector<HTMLElement>('[data-col="a"] .sc-resize-handle');
    handle?.dispatchEvent(new MouseEvent('mousedown', { clientX: 200, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 240 })); // +40 → 140
    const headerA = container.querySelector<HTMLElement>('[data-col="a"]');
    expect(headerA?.style.flex).toBe('0 0 140px'); // live update before release

    document.dispatchEvent(new MouseEvent('mouseup', {}));
    expect(resized).toEqual([{ id: 'a', width: 140 }]); // persisted once on release

    // After release, further moves do nothing (listeners removed).
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 500 }));
    expect(resized).toHaveLength(1);
    grid.destroy();
  });

  it('clamps a shrink to the minimum width', () => {
    const container = document.createElement('div');
    const resized: number[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A', width: 100 }],
      onColumnResize: (_id, width) => resized.push(width),
    });
    const handle = container.querySelector<HTMLElement>('[data-col="a"] .sc-resize-handle');
    handle?.dispatchEvent(new MouseEvent('mousedown', { clientX: 200, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 0 })); // -200 → clamped to 40
    document.dispatchEvent(new MouseEvent('mouseup', {}));
    expect(resized).toEqual([40]);
    grid.destroy();
  });

  it('keeps the resize handle and sort indicator after a sort (label is a separate span)', () => {
    const container = document.createElement('div');
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A', width: 100 }],
      onColumnResize: () => undefined,
      onSort: () => undefined,
    });
    const headerA = container.querySelector<HTMLElement>('[data-col="a"]');
    headerA?.dispatchEvent(new MouseEvent('click', { bubbles: true })); // sort
    expect(headerA?.textContent).toContain('▲'); // indicator shown
    expect(headerA?.querySelector('.sc-resize-handle')).not.toBeNull(); // handle survives
    grid.destroy();
  });

  it('swallows the synthetic sort click that follows a resize drag, but not a later genuine click', () => {
    const container = document.createElement('div');
    const sorts: string[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A', width: 100 }],
      onColumnResize: () => undefined,
      onSort: (id) => sorts.push(id),
    });
    const handle = container.querySelector<HTMLElement>('[data-col="a"] .sc-resize-handle');
    const headerA = container.querySelector<HTMLElement>('[data-col="a"]');

    handle?.dispatchEvent(new MouseEvent('mousedown', { clientX: 200, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 150 })); // real drag (shrink)
    document.dispatchEvent(new MouseEvent('mouseup', {}));
    headerA?.dispatchEvent(new MouseEvent('click', { bubbles: true })); // synthetic post-drag click
    expect(sorts).toEqual([]); // swallowed — no sort, no SUBSCRIBE_UPDATE

    headerA?.dispatchEvent(new MouseEvent('click', { bubbles: true })); // a genuine later click
    expect(sorts).toEqual(['a']); // sorts normally
    grid.destroy();
  });

  it('removes the drag listeners on destroy so an interrupted drag does not fire late', () => {
    const container = document.createElement('div');
    const resized: number[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A', width: 100 }],
      onColumnResize: (_id, width) => resized.push(width),
    });
    const handle = container.querySelector<HTMLElement>('[data-col="a"] .sc-resize-handle');
    handle?.dispatchEvent(new MouseEvent('mousedown', { clientX: 200, bubbles: true }));
    grid.destroy(); // teardown mid-drag

    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 300 }));
    document.dispatchEvent(new MouseEvent('mouseup', {}));
    expect(resized).toEqual([]); // listeners gone — nothing fires after destroy
  });
});

describe('SolisGrid column reorder', () => {
  function cols() {
    return [
      { id: 'a', title: 'A' },
      { id: 'b', title: 'B' },
      { id: 'c', title: 'C' },
    ];
  }

  // The drop is detected from the mouseup's target bubbling to the document listener, so the grid must
  // be attached to the document for these interaction tests.
  function attachedContainer(): HTMLElement {
    const container = document.createElement('div');
    document.body.appendChild(container);
    return container;
  }

  function drag(container: HTMLElement, fromId: string, toCell: HTMLElement | null): void {
    container
      .querySelector<HTMLElement>(`[data-col="${fromId}"]`)
      ?.dispatchEvent(new MouseEvent('mousedown', { clientX: 10, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 40 })); // real drag (>4px)
    toCell?.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));
  }

  type Move = { dragged: string; target: string; position: 'before' | 'after' };

  it('emits a semantic move: AFTER the target dragging rightward, BEFORE dragging leftward', () => {
    const container = attachedContainer();
    const moves: Move[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: cols(),
      onColumnReorder: (dragged, target, position) => moves.push({ dragged, target, position }),
    });
    drag(container, 'a', container.querySelector<HTMLElement>('[data-col="c"]')); // a→c rightward
    expect(moves.at(-1)).toEqual({ dragged: 'a', target: 'c', position: 'after' });
    drag(container, 'c', container.querySelector<HTMLElement>('[data-col="a"]')); // c→a leftward
    expect(moves.at(-1)).toEqual({ dragged: 'c', target: 'a', position: 'before' });
    grid.destroy();
    container.remove();
  });

  it('ignores a drop on another grid’s header cell (drop target scoped to this grid)', () => {
    const containerA = attachedContainer();
    const containerB = attachedContainer();
    const moves: Move[] = [];
    const gridA = new SolisGrid(containerA, emptySource(), {
      columns: cols(),
      onColumnReorder: (dragged, target, position) => moves.push({ dragged, target, position }),
    });
    const gridB = new SolisGrid(containerB, emptySource(), { columns: [{ id: 'x', title: 'X' }] });

    drag(containerA, 'a', containerB.querySelector<HTMLElement>('[data-col="x"]'));
    expect(moves).toEqual([]); // x isn't grid A's column — no reorder
    gridA.destroy();
    gridB.destroy();
    containerA.remove();
    containerB.remove();
  });

  it('does not reorder on a plain header click (no drag) — that path sorts', () => {
    const container = attachedContainer();
    const moves: Move[] = [];
    const sorts: string[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: cols(),
      onColumnReorder: (dragged, target, position) => moves.push({ dragged, target, position }),
      onSort: (id) => sorts.push(id),
    });
    const cellA = container.querySelector<HTMLElement>('[data-col="a"]');
    cellA?.dispatchEvent(new MouseEvent('mousedown', { clientX: 10, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mouseup', { bubbles: true })); // no move
    cellA?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(moves).toEqual([]); // no reorder
    expect(sorts).toEqual(['a']); // sorted instead
    grid.destroy();
    container.remove();
  });

  it('ignores a drop on the same column', () => {
    const container = attachedContainer();
    const moves: Move[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: cols(),
      onColumnReorder: (dragged, target, position) => moves.push({ dragged, target, position }),
    });
    const cellA = container.querySelector<HTMLElement>('[data-col="a"]');
    cellA?.dispatchEvent(new MouseEvent('mousedown', { clientX: 10, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 40 }));
    cellA?.dispatchEvent(new MouseEvent('mouseup', { bubbles: true })); // drop on itself
    expect(moves).toEqual([]);
    grid.destroy();
    container.remove();
  });

  it('ignores a drop on a BODY cell (only header cells are reorder targets)', () => {
    const container = attachedContainer();
    const moves: Move[] = [];
    const source: GridRowSource = {
      rows: () => [{ key: 'r1', index: 0, fields: { a: '1', b: '2', c: '3' } }],
      total: () => 1,
      onChange: () => () => undefined,
    };
    const grid = new SolisGrid(container, source, {
      columns: cols(),
      onColumnReorder: (dragged, target, position) => moves.push({ dragged, target, position }),
    });
    // Start a header drag on 'a', release over a BODY cell of column 'c'.
    container
      .querySelector<HTMLElement>('.sc-grid-header [data-col="a"]')
      ?.dispatchEvent(new MouseEvent('mousedown', { clientX: 10, bubbles: true }));
    document.dispatchEvent(new MouseEvent('mousemove', { clientX: 40 }));
    container
      .querySelector<HTMLElement>('.sc-row [data-col="c"]')
      ?.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }));
    expect(moves).toEqual([]); // a body cell is not a reorder drop target
    grid.destroy();
    container.remove();
  });

  it('does not reorder across pin regions (a cross-region drop is a no-op)', () => {
    const container = attachedContainer();
    const moves: Move[] = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A', pinned: 'left' },
        { id: 'b', title: 'B' },
        { id: 'c', title: 'C' },
      ],
      onColumnReorder: (dragged, target, position) => moves.push({ dragged, target, position }),
    });
    // Drag the pinned column a onto the centre column c — different region → ignored.
    drag(container, 'a', container.querySelector<HTMLElement>('[data-col="c"]'));
    expect(moves).toEqual([]);
    grid.destroy();
    container.remove();
  });

  it('setColumns updates the chooser menu list', () => {
    const container = attachedContainer();
    const grid = new SolisGrid(container, emptySource(), {
      columns: cols(),
      columnMenu: [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: false },
        { id: 'c', title: 'C', hidden: false },
      ],
      onColumnVisibilityChange: () => undefined,
    });
    grid.setColumns(
      [
        { id: 'a', title: 'A' },
        { id: 'c', title: 'C' },
      ],
      undefined,
      [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: true },
        { id: 'c', title: 'C', hidden: false },
      ]
    );
    container
      .querySelector<HTMLElement>('.sc-grid-header')
      ?.dispatchEvent(new MouseEvent('contextmenu', { clientX: 5, clientY: 5, bubbles: true }));
    const items = [...document.querySelectorAll('.sc-col-menu-item')].map((i) => i.textContent);
    expect(items).toEqual(['☑ A', '☐ B', '☑ C']); // B now shows as hidden in the chooser
    document.querySelector<HTMLElement>('.sc-col-menu')?.remove();
    grid.destroy();
    container.remove();
  });

  it('setColumns rebuilds the header in the new order', () => {
    const container = document.createElement('div');
    const grid = new SolisGrid(container, emptySource(), { columns: cols() });
    grid.setColumns([
      { id: 'c', title: 'C' },
      { id: 'a', title: 'A' },
      { id: 'b', title: 'B' },
    ]);
    expect(
      [...container.querySelectorAll('.sc-grid-header .sc-cell')].map((c) => c.textContent)
    ).toEqual(['C', 'A', 'B']);
    grid.destroy();
  });
});

describe('SolisGrid column chooser (hide/show)', () => {
  function attached(): HTMLElement {
    const container = document.createElement('div');
    document.body.appendChild(container);
    return container;
  }

  function openMenu(container: HTMLElement): void {
    container
      .querySelector<HTMLElement>('.sc-grid-header')
      ?.dispatchEvent(new MouseEvent('contextmenu', { clientX: 5, clientY: 5, bubbles: true }));
  }

  it('opens a checklist on header right-click and toggles a visible column to hidden', () => {
    const container = attached();
    const changes: Array<{ id: string; visible: boolean }> = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A' },
        { id: 'b', title: 'B' },
      ],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: false },
      ],
      onColumnVisibilityChange: (id, visible) => changes.push({ id, visible }),
    });
    openMenu(container);
    const itemB = [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item')].find(
      (i) => i.dataset['col'] === 'b'
    );
    itemB
      ?.querySelector<HTMLElement>('.sc-col-menu-label')
      ?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(changes).toEqual([{ id: 'b', visible: false }]); // visible column → hide
    expect(document.querySelector('.sc-col-menu')).toBeNull(); // menu closes on select
    grid.destroy();
    container.remove();
  });

  it('toggles a hidden column back to visible', () => {
    const container = attached();
    const changes: Array<{ id: string; visible: boolean }> = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A' }],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: true },
      ],
      onColumnVisibilityChange: (id, visible) => changes.push({ id, visible }),
    });
    openMenu(container);
    const itemB = [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item')].find(
      (i) => i.dataset['col'] === 'b'
    );
    itemB
      ?.querySelector<HTMLElement>('.sc-col-menu-label')
      ?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(changes).toEqual([{ id: 'b', visible: true }]); // hidden column → show
    grid.destroy();
    container.remove();
  });

  it('closes the menu on an outside mousedown and removes its listeners on destroy', () => {
    const container = attached();
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A' }],
      columnMenu: [{ id: 'a', title: 'A', hidden: false }],
      onColumnVisibilityChange: () => undefined,
    });
    openMenu(container);
    expect(document.querySelector('.sc-col-menu')).not.toBeNull();
    document.dispatchEvent(new MouseEvent('mousedown', { bubbles: true })); // outside click
    expect(document.querySelector('.sc-col-menu')).toBeNull();

    openMenu(container);
    grid.destroy(); // teardown with the menu open
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    container.remove();
  });

  it('disables hiding the last visible column (one must remain)', () => {
    const container = attached();
    const changes: Array<{ id: string; visible: boolean }> = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A' }],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false }, // the only visible column
        { id: 'b', title: 'B', hidden: true },
      ],
      onColumnVisibilityChange: (id, visible) => changes.push({ id, visible }),
    });
    openMenu(container);
    const labelA = [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item')]
      .find((i) => i.dataset['col'] === 'a')
      ?.querySelector<HTMLElement>('.sc-col-menu-label');
    expect(labelA?.classList.contains('sc-col-menu-item-disabled')).toBe(true);
    labelA?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(changes).toEqual([]); // clicking the last visible column does nothing
    document.querySelector('.sc-col-menu')?.remove(); // a disabled label doesn't close the menu — clean up
    grid.destroy();
    container.remove();
  });

  it('renders no chooser without a columnMenu + callback', () => {
    const container = attached();
    const grid = new SolisGrid(container, emptySource(), { columns: [{ id: 'a', title: 'A' }] });
    openMenu(container);
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    grid.destroy();
    container.remove();
  });

  function pinGrid(
    container: HTMLElement,
    onPin: (id: string, pin: 'left' | 'right' | null) => void
  ) {
    return new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A', pinned: 'left' },
        { id: 'b', title: 'B' },
      ],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false, pinned: 'left' },
        { id: 'b', title: 'B', hidden: false },
      ],
      onColumnPinChange: onPin,
    });
  }
  const pinBtn = (col: string, side: 'left' | 'right'): HTMLButtonElement | null =>
    [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item')]
      .find((i) => i.dataset['col'] === col)
      ?.querySelector<HTMLButtonElement>(`.sc-col-pin[data-pin="${side}"]`) ?? null;

  it('shows pin toggles with the active side pressed, opens the chooser on the pin callback alone', () => {
    const container = attached();
    const grid = pinGrid(container, () => undefined);
    openMenu(container); // opens with onColumnPinChange even though onColumnVisibilityChange is absent
    expect(document.querySelector('.sc-col-menu')).not.toBeNull();
    expect(pinBtn('a', 'left')?.getAttribute('aria-checked')).toBe('true'); // A is pinned left
    expect(pinBtn('a', 'right')?.getAttribute('aria-checked')).toBe('false');
    expect(pinBtn('b', 'left')?.getAttribute('aria-checked')).toBe('false'); // B unpinned
    document.querySelector('.sc-col-menu')?.remove();
    grid.destroy();
    container.remove();
  });

  it('pins an unpinned column, and re-clicking the active side unpins', () => {
    const container = attached();
    const pins: Array<{ id: string; pin: 'left' | 'right' | null }> = [];
    const grid = pinGrid(container, (id, pin) => pins.push({ id, pin }));
    openMenu(container);
    pinBtn('b', 'right')?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(pins).toEqual([{ id: 'b', pin: 'right' }]); // unpinned → pin right
    expect(document.querySelector('.sc-col-menu')).toBeNull(); // closes after a pin action

    openMenu(container);
    pinBtn('a', 'left')?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(pins.at(-1)).toEqual({ id: 'a', pin: null }); // re-clicking the pinned side unpins
    grid.destroy();
    container.remove();
  });

  it('switches the pin side (left → right) in one click', () => {
    const container = attached();
    const pins: Array<{ id: string; pin: 'left' | 'right' | null }> = [];
    const grid = pinGrid(container, (id, pin) => pins.push({ id, pin }));
    openMenu(container);
    pinBtn('a', 'right')?.dispatchEvent(new MouseEvent('click', { bubbles: true })); // A is pinned left
    expect(pins).toEqual([{ id: 'a', pin: 'right' }]);
    grid.destroy();
    container.remove();
  });

  // Keyboard operability (accessibility Q5, issue #53): the chooser opens, navigates, and activates from
  // the keyboard, with a `role=menu` / `menuitemcheckbox` structure + roving tabindex.
  const chooserGrid = (container: HTMLElement, opts: Partial<SolisGridOptions> = {}): SolisGrid =>
    new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A' },
        { id: 'b', title: 'B' },
      ],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: false },
      ],
      keyboardNavigation: true,
      onColumnVisibilityChange: () => undefined,
      ...opts,
    });
  const gridRoot = (container: HTMLElement): HTMLElement | null =>
    container.querySelector<HTMLElement>('.sc-grid');
  const openViaKeyboard = (root: HTMLElement | null): void => {
    root?.focus();
    root?.dispatchEvent(
      new KeyboardEvent('keydown', { key: 'F10', shiftKey: true, bubbles: true })
    );
  };

  it('opens from the keyboard (Shift+F10), moves focus into the menu, and marks up ARIA', () => {
    const container = attached();
    const grid = chooserGrid(container);
    openViaKeyboard(gridRoot(container));

    const menu = document.querySelector<HTMLElement>('.sc-col-menu');
    expect(menu).not.toBeNull();
    expect(menu?.getAttribute('role')).toBe('menu');
    const first = menu?.querySelector<HTMLElement>('.sc-col-menu-label');
    expect(document.activeElement).toBe(first); // focus moved into the menu (WAI-ARIA menu pattern)
    expect(first?.getAttribute('role')).toBe('menuitemcheckbox');
    expect(first?.getAttribute('aria-checked')).toBe('true'); // A is visible
    expect(first?.tabIndex).toBe(0); // the single roving tab stop
    grid.destroy();
    container.remove();
  });

  it('the ContextMenu key also opens the chooser', () => {
    const container = attached();
    const grid = chooserGrid(container);
    const root = gridRoot(container);
    root?.focus();
    root?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ContextMenu', bubbles: true }));
    expect(document.querySelector('.sc-col-menu')).not.toBeNull();
    grid.destroy();
    container.remove();
  });

  it('ArrowDown / ArrowUp move the roving tab stop through the items', () => {
    const container = attached();
    const grid = chooserGrid(container);
    openViaKeyboard(gridRoot(container));
    const menu = document.querySelector<HTMLElement>('.sc-col-menu');
    const labels = [...(menu?.querySelectorAll<HTMLElement>('.sc-col-menu-label') ?? [])];

    expect(document.activeElement).toBe(labels[0]);
    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(document.activeElement).toBe(labels[1]);
    expect(labels[1]?.tabIndex).toBe(0);
    expect(labels[0]?.tabIndex).toBe(-1); // only one tab stop at a time
    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', bubbles: true }));
    expect(document.activeElement).toBe(labels[0]);
    grid.destroy();
    container.remove();
  });

  it('Enter on a focused visibility item toggles it, closes the menu, and returns focus to the grid', () => {
    const container = attached();
    const changes: Array<{ id: string; visible: boolean }> = [];
    const grid = chooserGrid(container, {
      onColumnVisibilityChange: (id: string, visible: boolean) => changes.push({ id, visible }),
    });
    const root = gridRoot(container);
    openViaKeyboard(root);
    const menu = document.querySelector<HTMLElement>('.sc-col-menu');

    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true })); // → B
    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
    expect(changes).toEqual([{ id: 'b', visible: false }]); // B toggled hidden
    expect(document.querySelector('.sc-col-menu')).toBeNull(); // closes on activate
    expect(document.activeElement).toBe(root); // focus returned to the grid
    grid.destroy();
    container.remove();
  });

  it('Space activates a focused pin toggle', () => {
    const container = attached();
    const pins: Array<{ id: string; pin: 'left' | 'right' | null }> = [];
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A', pinned: 'left' },
        { id: 'b', title: 'B' },
      ],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false, pinned: 'left' },
        { id: 'b', title: 'B', hidden: false },
      ],
      keyboardNavigation: true,
      onColumnPinChange: (id, pin) => pins.push({ id, pin }),
    });
    openViaKeyboard(gridRoot(container));
    const menu = document.querySelector<HTMLElement>('.sc-col-menu');

    // No visibility handler here, so the first item is A's left-pin toggle (active → Space unpins it).
    expect(document.activeElement).toBe(menu?.querySelector('.sc-col-pin[data-pin="left"]'));
    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: ' ', bubbles: true }));
    expect(pins).toEqual([{ id: 'a', pin: null }]);
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('Escape closes the menu and returns focus to the grid', () => {
    const container = attached();
    const grid = chooserGrid(container);
    const root = gridRoot(container);
    openViaKeyboard(root);
    const menu = document.querySelector<HTMLElement>('.sc-col-menu');

    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    expect(document.activeElement).toBe(root);
    grid.destroy();
    container.remove();
  });

  it('restores focus to the opener on close even without keyboardNavigation (selection-only grid)', () => {
    const container = attached();
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A' },
        { id: 'b', title: 'B' },
      ],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: false },
      ],
      selectionMode: 'multiple', // the root is focusable via selection, but keyboardNavigation is OFF
      onColumnVisibilityChange: () => undefined,
    });
    const root = gridRoot(container);
    openViaKeyboard(root); // Shift+F10 from the focused root
    expect(document.querySelector('.sc-col-menu')).not.toBeNull();
    document
      .querySelector<HTMLElement>('.sc-col-menu')
      ?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    // returnFocusToRoot would no-op here (no keyboardNav); restoring the captured opener still works.
    expect(document.activeElement).toBe(root);
    grid.destroy();
    container.remove();
  });

  it('Home / End jump to the first / last item; Tab closes and returns focus', () => {
    const container = attached();
    const grid = chooserGrid(container);
    const root = gridRoot(container);
    openViaKeyboard(root);
    const menu = document.querySelector<HTMLElement>('.sc-col-menu');
    const labels = [...(menu?.querySelectorAll<HTMLElement>('.sc-col-menu-label') ?? [])];

    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'End', bubbles: true }));
    expect(document.activeElement).toBe(labels.at(-1));
    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Home', bubbles: true }));
    expect(document.activeElement).toBe(labels[0]);

    menu?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true }));
    expect(document.querySelector('.sc-col-menu')).toBeNull(); // Tab closes (no focus escape behind it)
    expect(document.activeElement).toBe(root);
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid pinned columns', () => {
  // jsdom has no layout/sticky; assert the applied styles/offsets + scrollLeft sync. The visual
  // fixation while horizontally scrolling is covered by the dev-harness Playwright smoke test.
  function pinnedGrid(container: HTMLElement) {
    return new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'a', title: 'A', width: 100, pinned: 'left' },
        { id: 'b', title: 'B', width: 100, pinned: 'left' },
        { id: 'c', title: 'C', width: 100 },
        { id: 'd', title: 'D', width: 100, pinned: 'right' },
      ],
    });
  }

  it('applies sticky positioning + cumulative offsets to pinned header cells', () => {
    const container = document.createElement('div');
    const grid = pinnedGrid(container);
    const cell = (id: string): HTMLElement | null =>
      container.querySelector<HTMLElement>(`.sc-grid-header [data-col="${id}"]`);

    expect(cell('a')?.classList.contains('sc-pinned')).toBe(true);
    expect(cell('a')?.style.position).toBe('sticky');
    expect(cell('a')?.style.left).toBe('0px'); // first left-pin
    expect(cell('b')?.style.left).toBe('100px'); // after a's 100px
    expect(cell('d')?.style.right).toBe('0px'); // only right-pin
    expect(cell('c')?.classList.contains('sc-pinned')).toBe(false); // centre column not sticky
    grid.destroy();
  });

  it('switches to fixed content-width layout (spacer width = sum of column widths)', () => {
    const container = document.createElement('div');
    const grid = pinnedGrid(container);
    expect(container.querySelector<HTMLElement>('.sc-grid-spacer')?.style.width).toBe('400px');
    expect(container.querySelector<HTMLElement>('.sc-grid-header')?.style.overflow).toBe('hidden');
    grid.destroy();
  });

  it('mirrors the body horizontal scroll onto the header', () => {
    const container = document.createElement('div');
    const grid = pinnedGrid(container);
    const body = container.querySelector<HTMLElement>('.sc-grid-body');
    const header = container.querySelector<HTMLElement>('.sc-grid-header');
    if (body) {
      body.scrollLeft = 75;
      body.dispatchEvent(new Event('scroll'));
    }
    expect(header?.scrollLeft).toBe(75);
    grid.destroy();
  });

  it('does not switch to fixed layout when no column is pinned (flex stays)', () => {
    const container = document.createElement('div');
    const grid = new SolisGrid(container, emptySource(), { columns: [{ id: 'a', title: 'A' }] });
    expect(container.querySelector<HTMLElement>('.sc-grid-spacer')?.style.width).toBe('');
    grid.destroy();
  });

  it('applies sticky to grouped header leaf + group cells when the group is pinned', () => {
    const container = document.createElement('div');
    const grid = new SolisGrid(container, emptySource(), {
      columns: [
        { id: 'bid', title: 'Bid', width: 100, pinned: 'left' },
        { id: 'ask', title: 'Ask', width: 100, pinned: 'left' },
        { id: 'last', title: 'Last', width: 100 },
      ],
      headerRows: [
        [
          { id: 'group:g0', title: 'Quote', leafIds: ['bid', 'ask'], colSpan: 2, rowSpan: 1 },
          { id: 'last', title: 'Last', leafIds: ['last'], colSpan: 1, rowSpan: 2 },
        ],
        [
          { id: 'bid', title: 'Bid', leafIds: ['bid'], colSpan: 1, rowSpan: 1 },
          { id: 'ask', title: 'Ask', leafIds: ['ask'], colSpan: 1, rowSpan: 1 },
        ],
      ],
    });
    const groupCell = container.querySelector<HTMLElement>('.sc-group-cell');
    expect(groupCell?.classList.contains('sc-pinned')).toBe(true);
    expect(groupCell?.style.left).toBe('0px'); // group anchored at its first leaf (bid) offset
    const bid = container.querySelector<HTMLElement>('.sc-grid-header [data-col="bid"]');
    const ask = container.querySelector<HTMLElement>('.sc-grid-header [data-col="ask"]');
    expect(bid?.style.left).toBe('0px');
    expect(ask?.style.left).toBe('100px'); // after bid's 100px
    grid.destroy();
  });
});

describe('SolisGrid inline editing', () => {
  interface Row {
    key: string;
    index: number;
    fields: Record<string, string>;
  }
  function controllable(initial: Row[]) {
    let rows = initial;
    const subs = new Set<() => void>();
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        subs.add(cb);
        return () => subs.delete(cb);
      },
    };
    return {
      source,
      setRows(next: Row[]) {
        rows = next;
        subs.forEach((cb) => {
          cb();
        });
      },
    };
  }

  function attached(): HTMLElement {
    const container = document.createElement('div');
    document.body.appendChild(container);
    return container;
  }

  function editableGrid(
    container: HTMLElement,
    source: GridRowSource,
    onCellEdit: (k: string, c: string, v: string) => void
  ) {
    return new SolisGrid(container, source, {
      columns: [
        { id: 'symbol', title: 'Symbol' },
        { id: 'qty', title: 'Qty', editable: true },
      ],
      onCellEdit,
    });
  }

  function dblclick(container: HTMLElement, rowKey: string, columnId: string): void {
    container
      .querySelector<HTMLElement>(`.sc-row[data-key="${rowKey}"] [data-col="${columnId}"]`)
      ?.dispatchEvent(new MouseEvent('dblclick', { bubbles: true }));
  }
  const editor = (container: HTMLElement): HTMLInputElement | null =>
    container.querySelector<HTMLInputElement>('.sc-cell-editor');
  const row = (): Row[] => [{ key: 'A', index: 0, fields: { symbol: 'A', qty: '10' } }];

  it('opens an editor on an editable cell only, prefilled with the value', () => {
    const container = attached();
    const grid = editableGrid(container, controllable(row()).source, () => undefined);
    dblclick(container, 'A', 'symbol'); // not editable
    expect(editor(container)).toBeNull();
    dblclick(container, 'A', 'qty'); // editable
    expect(editor(container)?.value).toBe('10');
    grid.destroy();
    container.remove();
  });

  it('commits on Enter (once); the trailing blur does not double-fire', () => {
    const container = attached();
    const edits: Array<[string, string, string]> = [];
    const grid = editableGrid(container, controllable(row()).source, (k, c, v) =>
      edits.push([k, c, v])
    );
    dblclick(container, 'A', 'qty');
    const input = editor(container);
    if (input) {
      input.value = '42';
      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
      input.dispatchEvent(new Event('blur')); // the removal-induced blur must not re-commit
    }
    expect(edits).toEqual([['A', 'qty', '42']]);
    expect(editor(container)).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('cancels on Escape without committing or mutating the cell', () => {
    const container = attached();
    const edits: unknown[] = [];
    const grid = editableGrid(container, controllable(row()).source, (...a) => edits.push(a));
    dblclick(container, 'A', 'qty');
    const input = editor(container);
    if (input) {
      input.value = '99';
      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    }
    expect(edits).toEqual([]);
    expect(editor(container)).toBeNull();
    expect(container.querySelector('.sc-row[data-key="A"] [data-col="qty"]')?.textContent).toBe(
      '10'
    );
    grid.destroy();
    container.remove();
  });

  it('commits on blur', () => {
    const container = attached();
    const edits: Array<[string, string, string]> = [];
    const grid = editableGrid(container, controllable(row()).source, (k, c, v) =>
      edits.push([k, c, v])
    );
    dblclick(container, 'A', 'qty');
    const input = editor(container);
    if (input) {
      input.value = '7';
      input.dispatchEvent(new Event('blur'));
    }
    expect(edits).toEqual([['A', 'qty', '7']]);
    grid.destroy();
    container.remove();
  });

  it('does not reopen a pending cell', () => {
    const container = attached();
    const grid = editableGrid(container, controllable(row()).source, () => undefined);
    grid.setCellState('A', 'qty', 'pending');
    dblclick(container, 'A', 'qty');
    expect(editor(container)).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('applies pending/rejected cell state + title and clears it', () => {
    const container = attached();
    const grid = editableGrid(container, controllable(row()).source, () => undefined);
    const cell = (): HTMLElement | null =>
      container.querySelector('.sc-row[data-key="A"] [data-col="qty"]');
    grid.setCellState('A', 'qty', 'pending');
    expect(cell()?.classList.contains('sc-pending')).toBe(true);
    grid.setCellState('A', 'qty', 'rejected', 'exceeds limit');
    expect(cell()?.classList.contains('sc-pending')).toBe(false);
    expect(cell()?.classList.contains('sc-rejected')).toBe(true);
    expect(cell()?.getAttribute('title')).toBe('exceeds limit');
    grid.setCellState('A', 'qty', null);
    expect(cell()?.classList.contains('sc-rejected')).toBe(false);
    expect(cell()?.getAttribute('title')).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('re-applies keyed cell state after a row recycles and rebinds', () => {
    const container = attached();
    const ctl = controllable(row());
    const grid = editableGrid(container, ctl.source, () => undefined);
    grid.setCellState('A', 'qty', 'rejected', 'nope');
    ctl.setRows([{ key: 'B', index: 0, fields: { symbol: 'B', qty: '20' } }]); // A recycles out
    ctl.setRows(row()); // A rebinds (to a pooled cell)
    const cell = container.querySelector('.sc-row[data-key="A"] [data-col="qty"]');
    expect(cell?.classList.contains('sc-rejected')).toBe(true); // state followed the rowKey
    grid.destroy();
    container.remove();
  });

  it('clears a rejected cell when an authoritative DELTA changes its value', () => {
    const container = attached();
    const ctl = controllable(row());
    const grid = editableGrid(container, ctl.source, () => undefined);
    grid.setCellState('A', 'qty', 'rejected', 'nope');
    ctl.setRows([{ key: 'A', index: 0, fields: { symbol: 'A', qty: '11' } }]); // qty changes (DELTA)
    const cell = container.querySelector('.sc-row[data-key="A"] [data-col="qty"]');
    expect(cell?.classList.contains('sc-rejected')).toBe(false);
    grid.destroy();
    container.remove();
  });

  it('cancels an open editor on scroll without committing', () => {
    const container = attached();
    const edits: unknown[] = [];
    const grid = editableGrid(container, controllable(row()).source, (...a) => edits.push(a));
    dblclick(container, 'A', 'qty');
    const input = editor(container);
    if (input) {
      input.value = '5';
    }
    container.querySelector('.sc-grid-body')?.dispatchEvent(new Event('scroll'));
    expect(editor(container)).toBeNull();
    expect(edits).toEqual([]);
    grid.destroy();
    container.remove();
  });

  it('cancels (not commits) an open editor when a DELTA changes the edited cell', () => {
    const container = attached();
    const edits: unknown[] = [];
    const ctl = controllable(row());
    const grid = editableGrid(container, ctl.source, (...a) => edits.push(a));
    dblclick(container, 'A', 'qty');
    const input = editor(container);
    if (input) {
      input.value = '999';
    }
    ctl.setRows([{ key: 'A', index: 0, fields: { symbol: 'A', qty: '11' } }]); // DELTA: qty changes
    expect(editor(container)).toBeNull(); // editor cancelled
    expect(edits).toEqual([]); // the input's removal blur must NOT have committed
    expect(container.querySelector('.sc-row[data-key="A"] [data-col="qty"]')?.textContent).toBe(
      '11'
    );
    grid.destroy();
    container.remove();
  });

  it('a double-click inside the open editor does not restart it (keeps typed text)', () => {
    const container = attached();
    const grid = editableGrid(container, controllable(row()).source, () => undefined);
    dblclick(container, 'A', 'qty');
    const input = editor(container);
    if (input) {
      input.value = 'typed';
      input.dispatchEvent(new MouseEvent('dblclick', { bubbles: true }));
    }
    expect(editor(container)?.value).toBe('typed'); // same editor, text preserved
    grid.destroy();
    container.remove();
  });

  it('does not override position:sticky when editing a pinned cell', () => {
    const container = attached();
    const grid = new SolisGrid(container, controllable(row()).source, {
      columns: [
        { id: 'symbol', title: 'Symbol', width: 100, pinned: 'left' },
        { id: 'qty', title: 'Qty', width: 100, pinned: 'left', editable: true },
      ],
      onCellEdit: () => undefined,
    });
    dblclick(container, 'A', 'qty');
    const cell = container.querySelector<HTMLElement>('.sc-row[data-key="A"] [data-col="qty"]');
    expect(cell?.style.position).toBe('sticky'); // not clobbered to 'relative'
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid tree (hierarchy)', () => {
  function treeRow(
    key: string,
    index: number,
    label: string,
    depth: number,
    hasChildren: boolean
  ): PanelRow {
    return { key, index, fields: { label, _sc_depth: depth, _sc_hasChildren: hasChildren } };
  }
  function sourceOf(rows: PanelRow[]): GridRowSource {
    return { rows: () => rows, total: () => rows.length, onChange: () => () => undefined };
  }
  function mount(
    rows: PanelRow[],
    opts: Partial<{ expandedKeys: string[]; onToggleExpand: (k: string, e: boolean) => void }>
  ) {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, sourceOf(rows), {
      columns: [{ id: 'label', title: 'Name' }],
      hierarchical: true,
      ...opts,
    });
    return { container, grid };
  }
  const firstCell = (container: HTMLElement, key: string): HTMLElement | null =>
    container.querySelector<HTMLElement>(`.sc-row[data-key="${key}"] [data-col="label"]`);

  it('renders a depth indent + an expander caret driven by expandedKeys', () => {
    const rows = [treeRow('a', 0, 'Alpha', 0, true), treeRow('a-1', 1, 'Alpha-1', 1, false)];
    const { container, grid } = mount(rows, { expandedKeys: ['a'] });
    const aCell = firstCell(container, 'a');
    expect(aCell?.querySelector('.sc-caret-toggle')?.textContent).toBe('▾'); // expanded
    expect(aCell?.style.paddingLeft).toBe('8px'); // depth 0 → base padding only
    expect(aCell?.querySelector('.sc-tree-label')?.textContent).toBe('Alpha');
    const childCell = firstCell(container, 'a-1');
    expect(childCell?.querySelector('.sc-caret-toggle')).toBeNull(); // a leaf has no toggle
    expect(childCell?.style.paddingLeft).toBe('22px'); // 8 + 1*14
    grid.destroy();
    container.remove();
  });

  it('shows a collapsed caret for an unexpanded parent', () => {
    const { container, grid } = mount([treeRow('a', 0, 'Alpha', 0, true)], { expandedKeys: [] });
    expect(firstCell(container, 'a')?.querySelector('.sc-caret-toggle')?.textContent).toBe('▸');
    grid.destroy();
    container.remove();
  });

  it('a caret click requests the next expansion state', () => {
    const toggles: { key: string; expand: boolean }[] = [];
    const { container, grid } = mount([treeRow('a', 0, 'Alpha', 0, true)], {
      expandedKeys: [],
      onToggleExpand: (key, expand) => toggles.push({ key, expand }),
    });
    firstCell(container, 'a')
      ?.querySelector<HTMLElement>('.sc-caret-toggle')
      ?.dispatchEvent(new MouseEvent('click', { bubbles: true }));
    expect(toggles).toEqual([{ key: 'a', expand: true }]);
    grid.destroy();
    container.remove();
  });

  it('setExpandedKeys flips the caret glyph without a data change', () => {
    const { container, grid } = mount([treeRow('a', 0, 'Alpha', 0, true)], { expandedKeys: [] });
    expect(firstCell(container, 'a')?.querySelector('.sc-caret-toggle')?.textContent).toBe('▸');
    grid.setExpandedKeys(['a']);
    expect(firstCell(container, 'a')?.querySelector('.sc-caret-toggle')?.textContent).toBe('▾');
    grid.destroy();
    container.remove();
  });

  it('a non-hierarchical grid renders a plain first cell (no caret, no indent)', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, sourceOf([treeRow('a', 0, 'Alpha', 0, true)]), {
      columns: [{ id: 'label', title: 'Name' }],
    });
    const cell = firstCell(container, 'a');
    expect(cell?.querySelector('.sc-caret')).toBeNull();
    expect(cell?.textContent).toBe('Alpha');
    grid.destroy();
    container.remove();
  });

  it('editing an expander cell seeds the editor with the label only, not the caret', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, sourceOf([treeRow('a', 0, 'Alpha', 0, true)]), {
      columns: [{ id: 'label', title: 'Name', editable: true }],
      hierarchical: true,
      expandedKeys: ['a'],
      onCellEdit: () => undefined,
    });
    firstCell(container, 'a')?.dispatchEvent(new MouseEvent('dblclick', { bubbles: true }));
    const editor = container.querySelector<HTMLInputElement>('.sc-cell-editor');
    expect(editor?.value).toBe('Alpha'); // the ▾ caret is NOT folded into the edited text
    grid.destroy();
    container.remove();
  });

  it('a caret click never activates the row (even with no toggle handler)', () => {
    const activated: string[] = [];
    const { container, grid } = mount([treeRow('a', 0, 'Alpha', 0, true)], { expandedKeys: [] });
    grid.destroy();
    container.remove();
    // Re-mount with onRowActivate but NO onToggleExpand.
    const c2 = document.createElement('div');
    document.body.appendChild(c2);
    const g2 = new SolisGrid(c2, sourceOf([treeRow('a', 0, 'Alpha', 0, true)]), {
      columns: [{ id: 'label', title: 'Name' }],
      hierarchical: true,
      onRowActivate: (key) => activated.push(key),
    });
    c2.querySelector<HTMLElement>('.sc-row[data-key="a"] .sc-caret-toggle')?.dispatchEvent(
      new MouseEvent('click', { bubbles: true })
    );
    expect(activated).toEqual([]); // the caret is consumed; the row is not activated
    g2.destroy();
    c2.remove();
  });

  it('repaints the expander when hasChildren flips, preserving the value', () => {
    let rows: PanelRow[] = [treeRow('a', 0, 'Alpha', 0, false)]; // a leaf initially
    const subs = new Set<() => void>();
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        subs.add(cb);
        return () => subs.delete(cb);
      },
    };
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, source, {
      columns: [{ id: 'label', title: 'Name' }],
      hierarchical: true,
      expandedKeys: [],
    });
    expect(firstCell(container, 'a')?.querySelector('.sc-caret-toggle')).toBeNull(); // leaf: no caret
    rows = [treeRow('a', 0, 'Alpha', 0, true)]; // it gained a child (a field patch, not a column change)
    subs.forEach((cb) => {
      cb();
    });
    const cell = firstCell(container, 'a');
    expect(cell?.querySelector('.sc-caret-toggle')?.textContent).toBe('▸'); // caret appears
    expect(cell?.querySelector('.sc-tree-label')?.textContent).toBe('Alpha'); // value preserved
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid viewport + recycling', () => {
  function mutableSource(initial: PanelRow[]) {
    let rows = initial;
    const subs = new Set<() => void>();
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        subs.add(cb);
        return () => subs.delete(cb);
      },
    };
    return {
      source,
      set(next: PanelRow[]) {
        rows = next;
        subs.forEach((cb) => {
          cb();
        });
      },
    };
  }
  const r = (key: string, index: number): PanelRow => ({ key, index, fields: { label: key } });

  it('re-emits the viewport on data change (a small table never scrolls), but not redundantly', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ranges: [number, number][] = [];
    const ctl = mutableSource([]);
    const grid = new SolisGrid(container, ctl.source, {
      columns: [{ id: 'label', title: 'N' }],
      overscan: 8,
      onViewport: (first, last) => ranges.push([first, last]),
    });
    // Total 0 at mount ⇒ no viewport emitted (the SUBSCRIBE's initial window stands).
    expect(ranges).toEqual([]);
    ctl.set([r('a', 0), r('b', 1), r('c', 2), r('d', 3)]); // grow to 4 → window covers all rows
    expect(ranges).toEqual([[0, 3]]);
    ctl.set([r('a', 0), r('b', 1), r('c', 2), r('d', 3)]); // same total → no redundant emit
    expect(ranges).toEqual([[0, 3]]);
    ctl.set([r('a', 0)]); // shrink to 1 → window follows down
    expect(ranges).toEqual([
      [0, 3],
      [0, 0],
    ]);
    grid.destroy();
    container.remove();
  });

  it('clears data-key on a recycled row so a departed row no longer matches by key', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ctl = mutableSource([r('a', 0), r('b', 1)]);
    const grid = new SolisGrid(container, ctl.source, { columns: [{ id: 'label', title: 'N' }] });
    expect(container.querySelectorAll('.sc-row[data-key="b"]').length).toBe(1);
    ctl.set([r('a', 0)]); // b leaves the window → recycled
    expect(container.querySelectorAll('.sc-row[data-key="b"]').length).toBe(0);
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid filter row', () => {
  function emptySrc(): GridRowSource {
    return { rows: () => [], total: () => 0, onChange: () => () => undefined };
  }
  function mount(opts: {
    onFilterChange?: (f: GridFilter) => void;
    columns?: { id: string; title: string; filterKind?: 'text' | 'number' }[];
  }) {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: opts.columns ?? [
        { id: 'symbol', title: 'Symbol', filterKind: 'text' },
        { id: 'price', title: 'Price', filterKind: 'number' },
        { id: 'note', title: 'Note' }, // no filterKind → no input
      ],
      filterDebounceMs: 10,
      onFilterChange: opts.onFilterChange,
    });
    return { container, grid };
  }
  const input = (container: HTMLElement, col: string): HTMLInputElement | null =>
    container.querySelector<HTMLInputElement>(`.sc-filter-row [data-col="${col}"]`);

  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('renders a filter input per filterable column and none for the rest', () => {
    const { container, grid } = mount({ onFilterChange: () => undefined });
    expect(input(container, 'symbol')).not.toBeNull();
    expect(input(container, 'price')).not.toBeNull();
    expect(input(container, 'note')).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('does not render a filter row without a handler or any filterable column', () => {
    const a = document.createElement('div');
    new SolisGrid(a, emptySrc(), { columns: [{ id: 'x', title: 'X', filterKind: 'text' }] }); // no handler
    expect(a.querySelector('.sc-filter-row')).toBeNull();
    const b = document.createElement('div');
    new SolisGrid(b, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      onFilterChange: () => undefined,
    });
    expect(b.querySelector('.sc-filter-row')).toBeNull();
  });

  it('debounces and emits a structured filter from the inputs', () => {
    const emitted: GridFilter[] = [];
    const { container, grid } = mount({ onFilterChange: (f) => emitted.push(f) });
    const symbol = input(container, 'symbol');
    const price = input(container, 'price');
    if (symbol) {
      symbol.value = 'AAP';
      symbol.dispatchEvent(new Event('input'));
    }
    if (price) {
      price.value = '>=100';
      price.dispatchEvent(new Event('input'));
    }
    expect(emitted).toHaveLength(0); // debounced
    vi.advanceTimersByTime(10);
    expect(emitted.at(-1)).toEqual({
      clauses: [
        { column: 'symbol', op: 'contains', values: ['AAP'] },
        { column: 'price', op: 'gte', values: ['100'] },
      ],
    });
    grid.destroy();
    container.remove();
  });

  it('parses number ranges and bare equals', () => {
    const emitted: GridFilter[] = [];
    const { container, grid } = mount({ onFilterChange: (f) => emitted.push(f) });
    const price = input(container, 'price');
    if (price) {
      price.value = '100..200';
      price.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(10);
    expect(emitted.at(-1)).toEqual({
      clauses: [
        { column: 'price', op: 'gte', values: ['100'] },
        { column: 'price', op: 'lte', values: ['200'] },
      ],
    });
    if (price) {
      price.value = '42';
      price.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(10);
    expect(emitted.at(-1)).toEqual({ clauses: [{ column: 'price', op: 'eq', values: ['42'] }] });
    grid.destroy();
    container.remove();
  });

  it('ignores a non-numeric number input (no clause, no spurious round-trip)', () => {
    const emitted: GridFilter[] = [];
    const { container, grid } = mount({ onFilterChange: (f) => emitted.push(f) });
    const price = input(container, 'price');
    if (price) {
      price.value = '>';
      price.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(10);
    expect(emitted.at(-1)).toEqual({ clauses: [] });
    grid.destroy();
    container.remove();
  });

  it('setFilter populates the inputs (restore/revert) without emitting', () => {
    const emitted: GridFilter[] = [];
    const { container, grid } = mount({ onFilterChange: (f) => emitted.push(f) });
    grid.setFilter({
      clauses: [
        { column: 'symbol', op: 'contains', values: ['MSFT'] },
        { column: 'price', op: 'gte', values: ['10'] },
        { column: 'price', op: 'lte', values: ['20'] },
      ],
    });
    expect(input(container, 'symbol')?.value).toBe('MSFT');
    expect(input(container, 'price')?.value).toBe('10..20');
    vi.advanceTimersByTime(50);
    expect(emitted).toHaveLength(0); // setFilter does not emit
    grid.destroy();
    container.remove();
  });

  it('setFilter cancels a pending debounced emit (a revert wins over a stale timer)', () => {
    const emitted: GridFilter[] = [];
    const { container, grid } = mount({ onFilterChange: (f) => emitted.push(f) });
    const symbol = input(container, 'symbol');
    if (symbol) {
      symbol.value = 'AAP';
      symbol.dispatchEvent(new Event('input')); // schedules a debounced emit
    }
    grid.setFilter({ clauses: [] }); // revert (e.g. on a reject) before the timer fires
    vi.advanceTimersByTime(50);
    expect(emitted).toHaveLength(0); // the pending emit was cancelled, not fired with the stale value
    expect(input(container, 'symbol')?.value).toBe('');
    grid.destroy();
    container.remove();
  });

  it('setColumns drops the filter row when no filterable column remains, and recreates it when one returns', () => {
    const { container, grid } = mount({ onFilterChange: () => undefined });
    expect(container.querySelector('.sc-filter-row')).not.toBeNull();
    // Every filterable column hidden ⇒ the row is removed.
    grid.setColumns([{ id: 'note', title: 'Note' }]);
    expect(container.querySelector('.sc-filter-row')).toBeNull();
    // A filterable column returns ⇒ the row is re-inserted (previously it stayed gone for the session).
    grid.setColumns([{ id: 'symbol', title: 'Symbol', filterKind: 'text' }]);
    expect(container.querySelector('.sc-filter-row')).not.toBeNull();
    expect(input(container, 'symbol')).not.toBeNull();
    grid.destroy();
    container.remove();
  });
});

/**
 * The grid asserts its OWN font family, from the single definition (#225).
 *
 * The shell chrome dropped its hardcoded family and inherits the one the ThemeEngine writes to the
 * document root — but this package has to render on a page with no engine and no body font, which the
 * dev-harness grid page is, so the grid keeps a family of its own (design gate).
 *
 * Asserted on the EMITTED stylesheet rather than a computed value, and deliberately: inside the shell
 * the root font is the same string, so a grid that had lost its family would still *compute* the right
 * value and every end-to-end check would pass. The only place the declaration is observable is the CSS
 * the package generates.
 */
describe('SolisGrid font family (#225)', () => {
  const styles = (): string => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const src: GridRowSource = { rows: () => [], total: () => 0, onChange: () => () => undefined };
    const grid = new SolisGrid(container, src, { columns: [{ id: 'x', title: 'X' }] });
    const css = document.getElementById('sc-grid-styles')?.textContent ?? '';
    grid.destroy();
    container.remove();
    return css;
  };

  it('declares the shared UI font on .sc-grid and the column menu', () => {
    const css = styles();
    expect(css).toContain(`font-family:${UI_FONT_FAMILY}`);
    // Both surfaces, because the column menu is a FIXED-position popover: it is not a descendant of
    // the grid, so it inherits from wherever it lands and cannot rely on the grid's own declaration.
    expect(
      css.match(
        new RegExp(`font-family:${UI_FONT_FAMILY.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}`, 'g')
      )
    ).toHaveLength(2);
  });

  /** The size and leading must survive the split out of the `font:` shorthand — the density token most of all. */
  it('keeps the density font-size token and the leading', () => {
    const css = styles();
    expect(css).toContain('font-size:var(--sc-font-size, 13px)');
    expect(css).toContain('line-height:1.5');
  });

  /**
   * The `font:` shorthand these rules used to carry also RESET weight and style. Splitting it to
   * longhand silently stopped doing that, so an embedding host with a bold or italic body would have
   * had a bold grid (MR review). This is the half of a shorthand nobody thinks about.
   */
  it('still resets weight and style, which the shorthand used to do', () => {
    const css = styles();
    expect(css).toContain('font-weight:normal');
    expect(css).toContain('font-style:normal');
    // The header is a descendant rule and keeps its own weight.
    expect(css).toContain('.sc-grid-header{');
    expect(css).toContain('font-weight:600');
  });
});

describe('SolisGrid search box', () => {
  function emptySrc(): GridRowSource {
    return { rows: () => [], total: () => 0, onChange: () => () => undefined };
  }
  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  /**
   * COLLAPSED at build (#223): the row exists but costs no height until something opens it. Asserted
   * on `hidden` AND on the element's presence, because the two say different things — present-and-open
   * is the old always-on behaviour, and absent is a grid that cannot search at all.
   */
  it('builds the search box collapsed, costing no height until opened', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      onSearchChange: () => undefined,
    });
    const row = container.querySelector<HTMLElement>('.sc-search');
    expect(row).not.toBeNull();
    expect(row?.hidden).toBe(true);
    expect(grid.canSearch()).toBe(true);
    expect(grid.isSearchOpen()).toBe(false);

    grid.openSearch();
    expect(row?.hidden).toBe(false);
    expect(grid.isSearchOpen()).toBe(true);
    grid.destroy();
    container.remove();
  });

  /** `canSearch` is the host's cue for whether to act on a find chord at all. */
  it('reports canSearch false when the grid has no box, so a chord can fall through', () => {
    const container = document.createElement('div');
    const grid = new SolisGrid(container, emptySrc(), { columns: [{ id: 'x', title: 'X' }] });
    expect(grid.canSearch()).toBe(false);
    grid.openSearch(); // a no-op rather than a throw: a caller never has to ask first
    expect(grid.isSearchOpen()).toBe(false);
    grid.destroy();
  });

  /**
   * Closing CLEARS and emits the cleared query. Leaving the server filtered while the only control for
   * it is hidden is the trap the removed loaded-rows bar's own toggle had to avoid — so this asserts
   * the EMISSION, not just the input's value: a cleared box with a live filter behind it looks fine.
   */
  it('clears the query and emits it when closed, so the rows come back', () => {
    const queries: string[] = [];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      filterDebounceMs: 10,
      onSearchChange: (q) => queries.push(q),
    });
    grid.openSearch();
    const box = container.querySelector<HTMLInputElement>('.sc-search-input');
    if (box) {
      box.value = 'AAPL';
      box.dispatchEvent(new Event('input'));
    }
    vi.advanceTimersByTime(10);
    expect(queries).toEqual(['AAPL']);

    grid.closeSearch();
    expect(container.querySelector<HTMLElement>('.sc-search')?.hidden).toBe(true);
    expect(box?.value).toBe('');
    expect(queries).toEqual(['AAPL', '']); // the cleared search reached the server
    grid.destroy();
    container.remove();
  });

  /** A close with nothing typed emits nothing — there is no filter to clear. */
  it('emits nothing on a close with an empty box', () => {
    const queries: string[] = [];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      onSearchChange: (q) => queries.push(q),
    });
    grid.openSearch();
    grid.closeSearch();
    expect(queries).toEqual([]);
    grid.destroy();
    container.remove();
  });

  /**
   * Escape closes it, and only when nothing NESTED claimed the key. `claimEscape()` pops and RUNS the
   * innermost layer and returns whether it handled it, so the condition is the negation — written
   * without the `!` first, which closed the box only when something else had already handled Escape.
   */
  it('closes on Escape, and yields to a nested escape layer', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      onSearchChange: () => undefined,
    });
    const box = container.querySelector<HTMLInputElement>('.sc-search-input');

    // A layer on the stack stands for something opened INSIDE the box: it must win.
    let innerClosed = false;
    const dispose = pushEscapeLayer(() => {
      innerClosed = true;
    });
    grid.openSearch();
    box?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    expect(innerClosed).toBe(true);
    expect(grid.isSearchOpen()).toBe(true); // the box survives; the Escape was spent on the layer
    dispose();

    // With the stack empty the box takes it.
    box?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    expect(grid.isSearchOpen()).toBe(false);
    grid.destroy();
    container.remove();
  });

  it('renders a search box only when searchable + a handler are set', () => {
    const a = document.createElement('div');
    new SolisGrid(a, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      onSearchChange: () => undefined,
    });
    expect(a.querySelector('.sc-search-input')).not.toBeNull();
    const b = document.createElement('div');
    new SolisGrid(b, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      onSearchChange: () => undefined,
    }); // not searchable
    expect(b.querySelector('.sc-search-input')).toBeNull();
    const c = document.createElement('div');
    new SolisGrid(c, emptySrc(), { columns: [{ id: 'x', title: 'X' }], searchable: true }); // no handler
    expect(c.querySelector('.sc-search-input')).toBeNull();
  });

  it('debounces and emits the trimmed search query; setSearch restores without emitting', () => {
    const queries: string[] = [];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      filterDebounceMs: 10,
      onSearchChange: (q) => queries.push(q),
    });
    const box = container.querySelector<HTMLInputElement>('.sc-search-input');
    if (box) {
      box.value = '  AAP  ';
      box.dispatchEvent(new Event('input'));
    }
    expect(queries).toHaveLength(0); // debounced
    vi.advanceTimersByTime(10);
    expect(queries).toEqual(['AAP']); // trimmed
    grid.setSearch('MSFT');
    expect(box?.value).toBe('MSFT');
    vi.advanceTimersByTime(20);
    expect(queries).toEqual(['AAP']); // setSearch does not emit
    grid.destroy();
    container.remove();
  });

  it('setSearch cancels a pending debounced emit (a revert wins over a stale timer)', () => {
    const queries: string[] = [];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySrc(), {
      columns: [{ id: 'x', title: 'X' }],
      searchable: true,
      filterDebounceMs: 10,
      onSearchChange: (q) => queries.push(q),
    });
    const box = container.querySelector<HTMLInputElement>('.sc-search-input');
    if (box) {
      box.value = 'AAP';
      box.dispatchEvent(new Event('input')); // schedules a debounced emit
    }
    grid.setSearch(''); // revert before the timer fires
    vi.advanceTimersByTime(50);
    expect(queries).toEqual([]); // the pending emit was cancelled
    expect(box?.value).toBe('');
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid keyboard navigation (T23)', () => {
  interface KRow {
    key: string;
    index: number;
    fields: Record<string, string>;
  }
  function controllable(initial: KRow[]) {
    let rows = initial;
    const subs = new Set<() => void>();
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        subs.add(cb);
        return () => subs.delete(cb);
      },
    };
    return {
      source,
      setRows(next: KRow[]) {
        rows = next;
        subs.forEach((cb) => {
          cb();
        });
      },
    };
  }
  const ROWS: KRow[] = [
    { key: 'A', index: 0, fields: { symbol: 'AAA', name: 'one' } },
    { key: 'B', index: 1, fields: { symbol: 'BBB', name: 'two' } },
    { key: 'C', index: 2, fields: { symbol: 'CCC', name: 'three' } },
  ];
  function mount(rows: KRow[] = ROWS) {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ctl = controllable(rows);
    const grid = new SolisGrid(container, ctl.source, {
      columns: [
        { id: 'symbol', title: 'Symbol' },
        { id: 'name', title: 'Name' },
      ],
      keyboardNavigation: true,
    });
    return { container, grid, ctl };
  }
  const root = (c: HTMLElement): HTMLElement | null => c.querySelector('.sc-grid');
  const key = (c: HTMLElement, k: string, opts: KeyboardEventInit = {}): void => {
    root(c)?.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true, ...opts }));
  };
  const focused = (c: HTMLElement): string | undefined =>
    c.querySelector<HTMLElement>('.sc-cell.sc-focus')?.id;

  it('sets up grid a11y attributes (rowcount/colcount, per-row rowindex, per-cell colindex + id)', () => {
    const { container, grid } = mount();
    const r = root(container);
    expect(r?.getAttribute('tabindex')).toBe('0');
    expect(r?.getAttribute('aria-rowcount')).toBe('3');
    expect(r?.getAttribute('aria-colcount')).toBe('2');
    expect(container.querySelector('.sc-row[data-key="A"]')?.getAttribute('aria-rowindex')).toBe(
      '1'
    );
    const cellA = container.querySelector<HTMLElement>('.sc-row[data-key="A"] [data-col="symbol"]');
    expect(cellA?.getAttribute('aria-colindex')).toBe('1');
    expect(cellA?.id).toBeTruthy();
    grid.destroy();
    container.remove();
  });

  it('Arrow keys initialize then move the focused cell (one at a time) + aria-activedescendant tracks it', () => {
    const { container, grid } = mount();
    key(container, 'ArrowDown'); // initialize → row A / symbol
    expect(
      container.querySelector('.sc-row[data-key="A"] [data-col="symbol"].sc-focus')
    ).not.toBeNull();
    expect(root(container)?.getAttribute('aria-activedescendant')).toBe(focused(container));
    key(container, 'ArrowDown'); // → row B
    expect(
      container.querySelector('.sc-row[data-key="B"] [data-col="symbol"].sc-focus')
    ).not.toBeNull();
    key(container, 'ArrowRight'); // → column name
    expect(
      container.querySelector('.sc-row[data-key="B"] [data-col="name"].sc-focus')
    ).not.toBeNull();
    expect(container.querySelectorAll('.sc-cell.sc-focus')).toHaveLength(1);
    grid.destroy();
    container.remove();
  });

  it('Home/End focus the first/last loaded row', () => {
    const { container, grid } = mount();
    key(container, 'End');
    expect(container.querySelector('.sc-row[data-key="C"] .sc-focus')).not.toBeNull();
    key(container, 'Home');
    expect(container.querySelector('.sc-row[data-key="A"] .sc-focus')).not.toBeNull();
    grid.destroy();
    container.remove();
  });

  it('focus follows its row by key across a re-sort, updating aria-rowindex', () => {
    const { container, grid, ctl } = mount();
    key(container, 'ArrowDown');
    key(container, 'ArrowDown'); // focus row B (index 1)
    expect(container.querySelector('.sc-row[data-key="B"] .sc-focus')).not.toBeNull();
    ctl.setRows([
      { key: 'B', index: 0, fields: { symbol: 'BBB', name: 'two' } },
      { key: 'A', index: 1, fields: { symbol: 'AAA', name: 'one' } },
      { key: 'C', index: 2, fields: { symbol: 'CCC', name: 'three' } },
    ]);
    const rowB = container.querySelector('.sc-row[data-key="B"]');
    expect(rowB?.querySelector('.sc-focus')).not.toBeNull(); // focus stayed on B
    expect(rowB?.getAttribute('aria-rowindex')).toBe('1'); // B is now the first row
    grid.destroy();
    container.remove();
  });

  it('a cell mousedown sets the focused cell', () => {
    const { container, grid } = mount();
    container
      .querySelector('.sc-row[data-key="C"] [data-col="name"]')
      ?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(
      container.querySelector('.sc-row[data-key="C"] [data-col="name"].sc-focus')
    ).not.toBeNull();
    grid.destroy();
    container.remove();
  });

  it('announces a streaming value change to the focused cell via the live region', () => {
    const { container, grid, ctl } = mount();
    key(container, 'ArrowDown'); // focus A / symbol
    ctl.setRows([
      { key: 'A', index: 0, fields: { symbol: 'ZZZ', name: 'one' } }, // focused cell value changed
      { key: 'B', index: 1, fields: { symbol: 'BBB', name: 'two' } },
      { key: 'C', index: 2, fields: { symbol: 'CCC', name: 'three' } },
    ]);
    expect(container.querySelector('.sc-grid-live')?.textContent).toContain('ZZZ');
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid selection + clipboard (T20)', () => {
  interface SRow {
    key: string;
    index: number;
    fields: Record<string, string>;
  }
  function controllable(initial: SRow[]) {
    let rows = initial;
    const subs = new Set<() => void>();
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb) => {
        subs.add(cb);
        return () => subs.delete(cb);
      },
    };
    return {
      source,
      setRows(next: SRow[]) {
        rows = next;
        subs.forEach((cb) => {
          cb();
        });
      },
    };
  }
  const ROWS: SRow[] = [
    { key: 'A', index: 0, fields: { symbol: 'AAA', name: 'one' } },
    { key: 'B', index: 1, fields: { symbol: 'BBB', name: 'two' } },
    { key: 'C', index: 2, fields: { symbol: 'CCC', name: 'three' } },
  ];
  function mount(rows: SRow[] = ROWS) {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ctl = controllable(rows);
    const grid = new SolisGrid(container, ctl.source, {
      columns: [
        { id: 'symbol', title: 'Symbol' },
        { id: 'name', title: 'Name' },
      ],
      keyboardNavigation: true,
      selectionMode: 'multiple',
    });
    return { container, grid, ctl };
  }
  const root = (c: HTMLElement): HTMLElement | null => c.querySelector('.sc-grid');
  const md = (c: HTMLElement, key: string, opts: MouseEventInit = {}): void => {
    c.querySelector(`.sc-row[data-key="${key}"] [data-col="symbol"]`)?.dispatchEvent(
      new MouseEvent('mousedown', { bubbles: true, ...opts })
    );
  };
  const kd = (c: HTMLElement, k: string, opts: KeyboardEventInit = {}): void => {
    root(c)?.dispatchEvent(new KeyboardEvent('keydown', { key: k, bubbles: true, ...opts }));
  };
  const selected = (c: HTMLElement): string[] =>
    [...c.querySelectorAll('.sc-row.sc-selected')]
      .map((r) => r.getAttribute('data-key') ?? '')
      .sort();

  it('marks the root aria-multiselectable', () => {
    const { container, grid } = mount();
    expect(root(container)?.getAttribute('aria-multiselectable')).toBe('true');
    grid.destroy();
    container.remove();
  });

  it('click selects a single row (+ aria-selected); clicking another moves the selection', () => {
    const { container, grid } = mount();
    md(container, 'A');
    expect(selected(container)).toEqual(['A']);
    expect(container.querySelector('.sc-row[data-key="A"]')?.getAttribute('aria-selected')).toBe(
      'true'
    );
    md(container, 'C');
    expect(selected(container)).toEqual(['C']);
    grid.destroy();
    container.remove();
  });

  it('Ctrl/Cmd-click toggles rows into a multi-selection', () => {
    const { container, grid } = mount();
    md(container, 'A');
    md(container, 'C', { ctrlKey: true });
    expect(selected(container)).toEqual(['A', 'C']);
    md(container, 'A', { ctrlKey: true }); // toggle A off
    expect(selected(container)).toEqual(['C']);
    grid.destroy();
    container.remove();
  });

  it('Shift-click selects the inclusive range from the anchor', () => {
    const { container, grid } = mount();
    md(container, 'A');
    md(container, 'C', { shiftKey: true });
    expect(selected(container)).toEqual(['A', 'B', 'C']);
    grid.destroy();
    container.remove();
  });

  it('Space selects the focused row; Ctrl/Cmd+Space toggles', () => {
    const { container, grid } = mount();
    kd(container, 'ArrowDown'); // focus row A
    kd(container, ' ');
    expect(selected(container)).toEqual(['A']);
    kd(container, 'ArrowDown'); // focus row B
    kd(container, ' ', { ctrlKey: true });
    expect(selected(container)).toEqual(['A', 'B']);
    grid.destroy();
    container.remove();
  });

  it('selection survives a re-sort (keyed by rowKey)', () => {
    const { container, grid, ctl } = mount();
    md(container, 'B');
    expect(selected(container)).toEqual(['B']);
    ctl.setRows([
      { key: 'B', index: 0, fields: { symbol: 'BBB', name: 'two' } },
      { key: 'A', index: 1, fields: { symbol: 'AAA', name: 'one' } },
      { key: 'C', index: 2, fields: { symbol: 'CCC', name: 'three' } },
    ]);
    expect(selected(container)).toEqual(['B']); // still selected after the reorder
    grid.destroy();
    container.remove();
  });

  it('mouse selection + copy work with selectionMode alone (no keyboardNavigation)', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ctl = controllable(ROWS);
    const grid = new SolisGrid(container, ctl.source, {
      columns: [
        { id: 'symbol', title: 'Symbol' },
        { id: 'name', title: 'Name' },
      ],
      selectionMode: 'multiple', // NO keyboardNavigation
    });
    md(container, 'A');
    expect(selected(container)).toEqual(['A']);
    root(container)?.focus();
    const captured: string[] = [];
    const ev = Object.assign(new Event('copy', { cancelable: true }), {
      clipboardData: {
        setData: (_type: string, value: string): void => {
          captured.push(value);
        },
      },
    });
    root(container)?.dispatchEvent(ev);
    expect(captured[0]).toContain('AAA');
    grid.destroy();
    container.remove();
  });

  it('a copy event writes the selection as TSV (header + selected rows, index order)', () => {
    const { container, grid } = mount();
    md(container, 'A');
    md(container, 'C', { ctrlKey: true });
    root(container)?.focus();
    const captured: string[] = [];
    const ev = Object.assign(new Event('copy', { cancelable: true }), {
      clipboardData: {
        setData: (_type: string, value: string): void => {
          captured.push(value);
        },
      },
    });
    root(container)?.dispatchEvent(ev);
    expect(captured).toHaveLength(1);
    expect(captured[0]).toContain('Symbol\tName'); // header row
    expect(captured[0]).toContain('AAA');
    expect(captured[0]).toContain('CCC');
    expect(captured[0]).not.toContain('BBB'); // B not selected
    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid inline row affordances (ADR-0029 §2 amendment, #148 slice 1b-1a)', () => {
  /** Shaped as a real `PanelRow` so the source needs no cast — a cast here would hide a contract drift. */
  type ARow = PanelRow;

  /** A source whose rows can be swapped, so recycling can be driven deterministically. */
  function controllable(initial: ARow[]) {
    let rows = initial;
    const subs = new Set<() => void>();
    const source: GridRowSource = {
      rows: () => rows,
      total: () => rows.length,
      onChange: (cb: () => void) => {
        subs.add(cb);
        return () => {
          subs.delete(cb);
        };
      },
    };
    return {
      source,
      setRows(next: ARow[]) {
        rows = next;
        subs.forEach((cb) => {
          cb();
        });
      },
    };
  }

  /** A cell handle that records its whole lifecycle, so recycling is observable. */
  /**
   * A cell handle with TWO affordances, so roving is exercised, and a `disabledIds` knob so the
   * enabled-only rules can be driven.
   */
  function recorder(disabledIds: Set<string> = new Set()) {
    const log: string[] = [];
    const create = (cell: HTMLElement) => {
      const make = (id: string): HTMLButtonElement => {
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'sc-inline-action';
        button.dataset['id'] = id;
        button.tabIndex = -1;
        cell.appendChild(button);
        return button;
      };
      const buttons = { one: make('one'), two: make('two') };
      log.push('create');
      return {
        update: (row: { key: string; fields: Record<string, unknown> }) => {
          log.push(`update:${row.key}`);
          for (const button of Object.values(buttons)) {
            button.dataset['for'] = row.key;
          }
          const status = row.fields['status'];
          buttons.one.textContent = typeof status === 'string' ? status : '';
        },
        release: () => {
          log.push('release');
          for (const button of Object.values(buttons)) {
            delete button.dataset['for'];
            button.textContent = '';
          }
        },
        controls: () => [
          { id: 'one', el: buttons.one, enabled: !disabledIds.has('one') },
          { id: 'two', el: buttons.two, enabled: !disabledIds.has('two') },
        ],
        dispose: () => log.push('dispose'),
      };
    };
    return { log, create };
  }

  function mount(rows: ARow[], width = 40, disabledIds?: Set<string>) {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ctl = controllable(rows);
    const rec = recorder(disabledIds);
    const grid = new SolisGrid(container, ctl.source, {
      columns: [{ id: 'symbol', title: 'Symbol' }],
      // `mountTableView` always enables this, and the cell's ARIA identity is gated on it — testing
      // without it would exercise a configuration the shell never produces.
      keyboardNavigation: true,
      rowActions: { width, create: rec.create },
    });
    return { container, grid, ctl, rec };
  }

  const ROWS: ARow[] = [
    { key: 'A', index: 0, fields: { symbol: 'AAA', status: 'ON' } },
    { key: 'B', index: 1, fields: { symbol: 'BBB', status: 'OFF' } },
  ];

  it('renders a synthetic action cell per row, pinned right by default', () => {
    const { container, grid } = mount(ROWS);
    const cells = container.querySelectorAll('.sc-row .sc-row-actions');
    expect(cells.length).toBe(2);
    expect(container.querySelectorAll('.sc-inline-action').length).toBe(4); // 2 rows x 2
    grid.destroy();
    container.remove();
  });

  it('the action column is NOT in the caller’s column set — it is framework chrome', () => {
    // The caller declared one column. Anything that re-resolves columns from metadata must not be able
    // to drop or reorder this one, which is why the grid appends it rather than the caller including it.
    const { container, grid } = mount(ROWS);
    grid.setColumns([{ id: 'symbol', title: 'Symbol' }]);
    expect(container.querySelectorAll('.sc-row .sc-row-actions').length).toBe(2);
    grid.destroy();
    container.remove();
  });

  it('updates the controls in place on a delta — never rewriting the cell', () => {
    const { container, grid, ctl } = mount(ROWS);
    const first = container.querySelector('.sc-row[data-key="A"] [data-id="one"]');
    expect(first?.textContent).toBe('ON');
    const second = ROWS[1];
    ctl.setRows(
      second ? [{ key: 'A', index: 0, fields: { symbol: 'AAA', status: 'OFF' } }, second] : []
    );
    const after = container.querySelector('.sc-row[data-key="A"] [data-id="one"]');
    expect(after).toBe(first); // the SAME element — the value path would have replaced it
    expect(after?.textContent).toBe('OFF');
    grid.destroy();
    container.remove();
  });

  it('RELEASES the cell before the row is recycled for a different key', () => {
    // The defect this design is most likely to have: a pooled row reused for another key while its
    // control still shows the previous row's state.
    const { container, grid, ctl, rec } = mount(ROWS);
    rec.log.length = 0;
    ctl.setRows([{ key: 'C', index: 0, fields: { symbol: 'CCC', status: 'ON' } }]);
    expect(rec.log).toContain('release');
    expect(rec.log.indexOf('release')).toBeLessThan(rec.log.lastIndexOf('update:C'));
    const buttons = [...container.querySelectorAll('.sc-inline-action')];
    // No pooled control still claims a departed row.
    expect(buttons.filter((b) => (b as HTMLElement).dataset['for'] === 'A').length).toBe(0);
    expect(buttons.filter((b) => (b as HTMLElement).dataset['for'] === 'B').length).toBe(0);
    grid.destroy();
    container.remove();
  });

  it('builds the controls ONCE per pooled cell, not once per bind', () => {
    const { container, grid, ctl, rec } = mount(ROWS);
    const creates = rec.log.filter((e) => e === 'create').length;
    ctl.setRows([{ key: 'C', index: 0, fields: { symbol: 'CCC', status: 'ON' } }]);
    ctl.setRows(ROWS);
    expect(rec.log.filter((e) => e === 'create').length).toBe(creates); // reused, not rebuilt
    grid.destroy();
    container.remove();
  });

  it('stops every row gesture the grid binds, so a button press is not also a row press', () => {
    // Asserted by LISTENING on the row: the previous version checked `event.bubbles`, which is a
    // property of the event and not of whether propagation was stopped — it passed with the
    // `stopPropagation` calls deleted.
    const { container, grid } = mount(ROWS);
    const rowEl = container.querySelector<HTMLElement>('.sc-row[data-key="A"]');
    const cell = rowEl?.querySelector<HTMLElement>('.sc-row-actions');
    const seen: string[] = [];
    const gestures = ['mousedown', 'click', 'dblclick', 'contextmenu'];
    for (const gesture of gestures) {
      rowEl?.addEventListener(gesture, () => {
        seen.push(gesture);
      });
    }
    for (const gesture of gestures) {
      cell?.dispatchEvent(new MouseEvent(gesture, { bubbles: true, cancelable: true }));
    }
    expect(seen).toEqual([]); // nothing reached the row
    grid.destroy();
    container.remove();
  });

  it('a pointer press into an affordance ENTERS cell interaction, so the keyboard continues', () => {
    // A click focuses the button natively. Without entering the mode, `cellInteraction` stays unset,
    // the root keeps its tab stop, and arrows/Escape from the focused button do nothing.
    const { container, grid } = mount(ROWS);
    affordance(container, 'A', 'two')?.focus();
    expect(root(container)?.tabIndex).toBe(-1);
    press(document.activeElement as HTMLElement, 'ArrowRight');
    expect(document.activeElement).toBe(affordance(container, 'A', 'one')); // wrapped from 'two'
    grid.destroy();
    container.remove();
  });

  it('a pointer entry moves VIRTUAL focus to the action cell, so Escape lands there', () => {
    // The action cell stops the root's mousedown handler, so without this Escape would restore
    // navigation to whatever cell was active before the click — or the first cell if none was.
    const { container, grid } = mount(ROWS);
    affordance(container, 'B', 'one')?.focus();
    press(document.activeElement as HTMLElement, 'Escape');
    const active = root(container)?.getAttribute('aria-activedescendant');
    const actionCell = container.querySelector('.sc-row[data-key="B"] .sc-row-actions');
    expect(active).toBe(actionCell?.id);
    grid.destroy();
    container.remove();
  });

  it('EXITS when a guard disables the affordance holding focus — it does not arm a neighbour', () => {
    // Two rules meeting. The refresh can invalidate the mode itself, so it is re-checked; and the
    // design is explicit that a remembered action which becomes unavailable exits rather than moving
    // focus to whatever is beside it — arming a different action than the one the user left is the
    // same defect as restoring by position. Without the re-check the disabled control also keeps
    // `tabIndex = 0` and comes back tabbable.
    const disabled = new Set<string>();
    const { container, grid, ctl } = mount(ROWS, 40, disabled);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    expect(document.activeElement).toBe(affordance(container, 'A', 'one'));
    disabled.add('one');
    ctl.setRows([...ROWS]); // a delta re-runs update() on the bound row
    expect(affordance(container, 'A', 'one')?.tabIndex).toBe(-1);
    expect(document.activeElement).toBe(gridRoot);
    expect(gridRoot?.tabIndex).toBe(0);
    grid.destroy();
    container.remove();
  });

  it('restores aria-activedescendant when focus leaves, not just the tab stop', () => {
    // Tabbing back in re-focuses the root, whose focus handler returns early when a focusCell already
    // exists — so a missing activedescendant would stay missing and the grid would announce nothing.
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    expect(gridRoot?.hasAttribute('aria-activedescendant')).toBe(false);
    press(document.activeElement as HTMLElement, 'Escape');
    expect(gridRoot?.getAttribute('aria-activedescendant')).toBeTruthy();
    grid.destroy();
    container.remove();
  });

  it('restores it on the TAB path too, where nothing else does', () => {
    // Escape restores it via the exit itself; Tab leaves through `focusout`, and only
    // `restoreRootTabStop` runs there. Asserting the Escape path alone left that call untested — the
    // mutation survived and said so.
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    const outside = document.createElement('button');
    document.body.appendChild(outside);
    press(document.activeElement as HTMLElement, 'Tab');
    affordance(container, 'A', 'one')?.dispatchEvent(
      new FocusEvent('focusout', { bubbles: true, relatedTarget: outside })
    );
    expect(gridRoot?.getAttribute('aria-activedescendant')).toBeTruthy();
    outside.remove();
    grid.destroy();
    container.remove();
  });

  it('gives the action cell an ARIA identity, so it can be a focus target', () => {
    // `applyFocusRing` points `aria-activedescendant` at a CELL ID. Skipping the whole per-column block
    // to protect the controls left the action cell with no id — a focus target announcing nothing.
    const { container, grid } = mount(ROWS);
    const cell = container.querySelector<HTMLElement>('.sc-row[data-key="A"] .sc-row-actions');
    expect(cell?.id).toBeTruthy();
    expect(cell?.getAttribute('aria-colindex')).toBe('2'); // after the one data column
    grid.destroy();
    container.remove();
  });

  it('releases and disposes handles when setColumns discards every row', () => {
    // setColumns rebuilds the body because the cells differ by column, which makes it a row-unbind
    // path exactly like the recycle in render(). Leaving it out leaked a handle per column change.
    const { container, grid, rec } = mount(ROWS);
    rec.log.length = 0;
    grid.setColumns([{ id: 'symbol', title: 'Symbol' }]);
    expect(rec.log.filter((e) => e === 'release').length).toBe(2);
    expect(rec.log.filter((e) => e === 'dispose').length).toBe(2);
    grid.destroy();
    container.remove();
  });

  // ── Focus: the two modes (grid.md, "Inline row affordances, and how focus works") ───────────────

  const root = (c: HTMLElement) => c.querySelector<HTMLElement>('.sc-grid');
  const affordance = (c: HTMLElement, rowKey: string, id: string) =>
    c.querySelector<HTMLButtonElement>(`.sc-row[data-key="${rowKey}"] [data-id="${id}"]`);
  const pressEnter = (el: HTMLElement) =>
    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }));
  const press = (el: HTMLElement, key: string) =>
    el.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }));

  /**
   * Put virtual focus on `rowKey`'s action cell the way a user does — click a data cell, then arrow
   * right onto it. Driven through the real path rather than a test-only seam, so it also proves the
   * synthetic column is arrow-reachable at all.
   */
  function focusActionCell(container: HTMLElement, _grid: SolisGrid, rowKey: string) {
    const gridRoot = root(container);
    const cell = container.querySelector<HTMLElement>(
      `.sc-row[data-key="${rowKey}"] [data-col="symbol"]`
    );
    cell?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, button: 0 }));
    gridRoot?.focus();
    press(gridRoot as HTMLElement, 'ArrowRight'); // symbol → the action column (the last one)
    return gridRoot;
  }

  it('Enter on the action cell enters cell interaction and focuses the first affordance', () => {
    // The WAI-ARIA grid pattern: Enter "disables grid navigation and places focus on the first widget".
    // Ahead of the editor / row-activate branches, or Enter would activate the ROW.
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    expect(document.activeElement).toBe(affordance(container, 'A', 'one'));
    grid.destroy();
    container.remove();
  });

  it('takes the root OUT of the tab sequence while inside the cell, and clears activedescendant', () => {
    // With both the root and the affordance at tabIndex 0, Shift+Tab lands back on the root instead of
    // leaving the grid backwards.
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    expect(gridRoot?.tabIndex).toBe(-1);
    expect(gridRoot?.hasAttribute('aria-activedescendant')).toBe(false);
    grid.destroy();
    container.remove();
  });

  it('roves between affordances with the arrows, one tab stop at a time', () => {
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    press(document.activeElement as HTMLElement, 'ArrowRight');
    expect(document.activeElement).toBe(affordance(container, 'A', 'two'));
    expect(affordance(container, 'A', 'one')?.tabIndex).toBe(-1);
    expect(affordance(container, 'A', 'two')?.tabIndex).toBe(0);
    press(document.activeElement as HTMLElement, 'ArrowLeft');
    expect(document.activeElement).toBe(affordance(container, 'A', 'one'));
    grid.destroy();
    container.remove();
  });

  it('Escape exits, restores the root tab stop, and returns focus there', () => {
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    press(document.activeElement as HTMLElement, 'Escape');
    expect(document.activeElement).toBe(gridRoot);
    expect(gridRoot?.tabIndex).toBe(0);
    grid.destroy();
    container.remove();
  });

  it('skips DISABLED affordances — a disabled button cannot take focus', () => {
    // `presentAction` disables rather than hides (a failing guard, a mixed toggle, one mid-flight), so
    // roving onto one would strand the mode with nothing focused.
    const { container, grid } = mount(ROWS, 40, new Set(['one']));
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    expect(document.activeElement).toBe(affordance(container, 'A', 'two')); // skipped 'one'
    grid.destroy();
    container.remove();
  });

  it('does not enter at all when every affordance is disabled', () => {
    // Entering a mode with nothing to act on strands the user in it.
    const { container, grid } = mount(ROWS, 40, new Set(['one', 'two']));
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    expect(document.activeElement).toBe(gridRoot);
    expect(gridRoot?.tabIndex).toBe(0);
    grid.destroy();
    container.remove();
  });

  it('exits and returns focus to the root when the row is recycled away', () => {
    // The general unbind case: DOM focus is inside a row about to be re-bound to a different key.
    const { container, grid, ctl } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    ctl.setRows([{ key: 'C', index: 0, fields: { symbol: 'CCC', status: 'ON' } }]);
    expect(document.activeElement).toBe(gridRoot);
    expect(gridRoot?.tabIndex).toBe(0);
    grid.destroy();
    container.remove();
  });

  it('exits when setColumns discards every row', () => {
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    grid.setColumns([{ id: 'symbol', title: 'Symbol' }]);
    expect(gridRoot?.tabIndex).toBe(0);
    grid.destroy();
    container.remove();
  });

  it('Tab does NOT restore the tab stop synchronously — the browser must move first', () => {
    // Restoring during the keydown puts the root back in the sequence BEFORE the move, so Shift+Tab
    // lands on it — the exact trap tabIndex=-1 was added to avoid.
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    press(document.activeElement as HTMLElement, 'Tab');
    expect(gridRoot?.tabIndex).toBe(-1); // still untabbable
    // ...and restored once focus has actually landed outside the cell.
    const outside = document.createElement('button');
    document.body.appendChild(outside);
    affordance(container, 'A', 'one')?.dispatchEvent(
      new FocusEvent('focusout', { bubbles: true, relatedTarget: outside })
    );
    expect(gridRoot?.tabIndex).toBe(0);
    outside.remove();
    grid.destroy();
    container.remove();
  });

  it('a focusout BETWEEN affordances of the same cell is not an exit', () => {
    // That is the roving mechanism working; treating it as an exit would end the mode on every arrow.
    const { container, grid } = mount(ROWS);
    const gridRoot = focusActionCell(container, grid, 'A');
    pressEnter(gridRoot as HTMLElement);
    affordance(container, 'A', 'one')?.dispatchEvent(
      new FocusEvent('focusout', {
        bubbles: true,
        relatedTarget: affordance(container, 'A', 'two'),
      })
    );
    expect(gridRoot?.tabIndex).toBe(-1); // still in the mode
    grid.destroy();
    container.remove();
  });

  it('disposes every handle on destroy, pooled ones included', () => {
    const { container, grid, ctl, rec } = mount(ROWS);
    ctl.setRows([{ key: 'C', index: 0, fields: { symbol: 'CCC', status: 'ON' } }]); // pools one row
    rec.log.length = 0;
    grid.destroy();
    expect(rec.log.filter((e) => e === 'dispose').length).toBe(2); // bound + pooled
    container.remove();
  });

  it('disposes the COLUMN once on destroy — and never on pooling churn', () => {
    // The column's own dispose is the only hook that means "this view is gone". A cell's fires on
    // ordinary scrolling too, so state that outlives a pooled cell (a toggle's in-flight set, keyed by
    // row) can only be released here. Asserting the churn case is the half that matters: a column
    // dispose that also fired on pooling would clear pending toggles on every scroll.
    const container = document.createElement('div');
    document.body.appendChild(container);
    const ctl = controllable(ROWS);
    const rec = recorder();
    let columnDisposed = 0;
    const grid = new SolisGrid(container, ctl.source, {
      columns: [{ id: 'symbol', title: 'Symbol' }],
      keyboardNavigation: true,
      rowActions: {
        width: 40,
        create: rec.create,
        dispose: () => {
          columnDisposed += 1;
        },
      },
    });
    ctl.setRows([{ key: 'C', index: 0, fields: { symbol: 'CCC', status: 'ON' } }]); // pools two rows
    grid.setColumns([{ id: 'symbol', title: 'Symbol' }]); // and rebuilds every cell
    expect(columnDisposed).toBe(0);
    grid.destroy();
    expect(columnDisposed).toBe(1);
    container.remove();
  });

  it('destroy survives a column that declares no dispose', () => {
    // It is optional, and the grid is the only caller — an unguarded call here would throw during
    // teardown and skip every cleanup after it in destroy().
    const { container, grid } = mount(ROWS);
    expect(() => {
      grid.destroy();
    }).not.toThrow();
    container.remove();
  });
});

describe('a recycled row advertises no position (#166)', () => {
  // The pool is the grid's central optimisation and its central hazard: a row element outlives the
  // data it displayed. The recycle path already clears every per-row trace — `data-key`, the
  // quick-search and focus classes, the selection mark, the action handles — because "a control that
  // keeps its old state is the likeliest defect in this design". `aria-rowindex` was the one it
  // missed, and it is the most consequential, because it is the ONLY honest way to ask for a row by
  // visual position: DOM order is pool-recycle order, not visual order.
  //
  // Nobody saw it. `display: none` also removes the row from the accessibility tree, so assistive
  // technology never encountered the stale index — only queries did, and they read it as real. It
  // cost `processes.spec.ts` a ~25% failure rate against rows that were not on screen.
  const rows = (n: number): PanelRow[] =>
    Array.from({ length: n }, (_, i) => ({
      index: i,
      key: `r${String(i)}`,
      fields: { a: String(i) },
    }));

  const mount = (
    all: PanelRow[],
    extra: Partial<SolisGridOptions> = {}
  ): { container: HTMLElement; grid: SolisGrid; set: (r: PanelRow[]) => void } => {
    let current = all;
    const listeners: (() => void)[] = [];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(
      container,
      {
        rows: () => current,
        total: () => current.length,
        onChange: (cb) => {
          listeners.push(cb);
          return () => undefined;
        },
      },
      // `aria-rowindex` is a keyboard-navigation affordance: the grid only publishes a row's visual
      // position when it is navigable, which is also the only configuration in which anything queries it.
      { columns: [{ id: 'a', title: 'A' }], rowHeight: 24, keyboardNavigation: true, ...extra }
    );
    return {
      container,
      grid,
      set: (r) => {
        current = r;
        listeners.forEach((cb) => {
          cb();
        });
      },
    };
  };

  it('drops aria-rowindex when a row leaves the window, and restores it on rebind', () => {
    const { container, grid, set } = mount(rows(6));
    // Sorted numerically, not read in DOM order — DOM order IS pool-recycle order, which is the
    // whole reason `aria-rowindex` exists and the reason a stale one is so misleading.
    const indexed = () =>
      [...container.querySelectorAll('.sc-row[aria-rowindex]')]
        .map((el) => Number(el.getAttribute('aria-rowindex')))
        .sort((a, b) => a - b);
    expect(indexed()).toEqual([1, 2, 3, 4, 5, 6]);

    // Two rows depart. Their elements stay in the DOM, pooled and hidden.
    set(rows(4));
    expect(container.querySelectorAll('.sc-row').length).toBeGreaterThanOrEqual(6);
    // The claim: a query by visual position now sees exactly the live rows — not the retired ones
    // still holding "5" and "6" and the values that went with them.
    expect(indexed()).toEqual([1, 2, 3, 4]);
    expect(container.querySelectorAll('.sc-row[data-key]').length).toBe(4);

    // ...and a pooled element re-bound to real data gets its position back.
    set(rows(6));
    expect(indexed()).toEqual([1, 2, 3, 4, 5, 6]);

    grid.destroy();
    container.remove();
  });

  it('drops cell ids, so a returning row cannot duplicate a DOM id', () => {
    // `cellDomId` mints an id per (rowKey, columnId). The pool is LIFO, so a key that leaves and
    // comes back is usually re-bound to a DIFFERENT element — and while its old element kept the id,
    // the document held it twice. Every id lookup resolves to whichever is first in DOM order, which
    // may be the hidden one, and `aria-activedescendant` addresses the focused cell BY ID: the focus
    // ring could name a cell that is not on screen. Raised by review, not by a failure.
    const { container, grid, set } = mount(rows(6));
    const ids = () =>
      [...container.querySelectorAll('.sc-cell[id]')].map((el) => el.id).filter((id) => id !== '');
    expect(new Set(ids()).size).toBe(ids().length);

    // The sequence matters, and the obvious one does not reproduce it: retire r3..r5 and bring all
    // three straight back, and every pooled element is reused, so bind overwrites each id and no
    // duplicate survives. (I wrote that version first; deleting the fix left it green.) The duplicate
    // needs a key to return while its OLD element stays retired — so retire three and bring back one.
    set(rows(3)); // r3, r4, r5 retire; the pool holds their elements, ids and all
    set(rows(4)); // r3 returns — LIFO hands it r5's element, and r3's own stays in the pool
    // The primary claim, and deliberately the one that does NOT depend on pool ordering: an id
    // exists only on a cell of a live row. It holds however the pool hands elements back, so a
    // change to that ordering cannot quietly turn this test into a no-op.
    for (const el of container.querySelectorAll('.sc-cell[id]')) {
      expect(el.closest('.sc-row')?.hasAttribute('data-key')).toBe(true);
    }
    // The sharper diagnostic, which does depend on LIFO to construct the collision — kept because
    // it names the actual consequence (two elements, one id) rather than the rule that prevents it.
    const seen = ids();
    expect(new Set(seen).size, `duplicate cell ids: ${seen.join(', ')}`).toBe(seen.length);

    grid.destroy();
    container.remove();
  });

  it('leaves no per-cell presentation state on a pooled row', () => {
    // The sweep's own claim, asserted rather than asserted-in-a-comment. A retired cell kept its
    // pending/rejected mark and the `title` explaining it — invisible, since the row is
    // `display: none`, and queryable, which is the half that has already cost this codebase a
    // debugging session. Nothing is lost by clearing: `cellStates` is keyed by (rowKey, columnId),
    // not by the pooled element, so a re-bound row gets its state back from the map.
    const { container, grid, set } = mount(rows(6));
    grid.setCellState('r5', 'a', 'rejected', 'nope');
    const cellOf = (key: string) => container.querySelector(`.sc-row[data-key="${key}"] .sc-cell`);
    expect(cellOf('r5')?.classList.contains('sc-rejected')).toBe(true);
    expect(cellOf('r5')?.getAttribute('title')).toBe('nope');

    set(rows(3)); // r5 retires while marked
    expect(container.querySelectorAll('.sc-cell.sc-rejected').length).toBe(0);
    expect(container.querySelectorAll('.sc-cell[title]').length).toBe(0);

    set(rows(6)); // ...and gets its state back on rebind, from the data-keyed map
    expect(cellOf('r5')?.classList.contains('sc-rejected')).toBe(true);
    expect(cellOf('r5')?.getAttribute('title')).toBe('nope');

    grid.destroy();
    container.remove();
  });

  it('drops a flash mid-animation, so a pooled row is not queryable as flashing', () => {
    // The line the previous test does not reach — raised by review, and it was a real gap in a claim
    // I had already made: deleting the flash removal left every other test here green while a pooled
    // row stayed matchable as `.sc-flash-up`. The flash is cleared by a timer, so a row retiring
    // mid-animation is exactly the window where it survives into the pool.
    const flashCols = [{ id: 'a', title: 'A', flashOnChange: true }];
    const at = (n: number, last: string): PanelRow[] =>
      Array.from({ length: n }, (_, i) => ({
        index: i,
        key: `r${String(i)}`,
        fields: { a: i === n - 1 ? last : String(i) },
      }));
    const { container, grid, set } = mount(at(6, '5'), { columns: flashCols });
    set(at(6, '99')); // r5's value jumps → flash up
    expect(container.querySelectorAll('.sc-cell.sc-flash-up').length).toBe(1);

    set(rows(3)); // r5 retires while still flashing
    expect(container.querySelectorAll('.sc-cell.sc-flash-up, .sc-cell.sc-flash-down').length).toBe(
      0
    );

    grid.destroy();
    container.remove();
  });

  it('drops aria-selected too, so no retired row reports itself as selected', () => {
    // The sibling defect, found by sweeping the recycle path rather than waiting for a report.
    // `applySelection` only ever walks the BOUND rows, so nothing else can clear this: a selected row
    // that scrolls out keeps `aria-selected="true"` indefinitely, and the recycle path removed only
    // the `sc-selected` CLASS — leaving the attribute that queries and assistive tech actually read.
    const { container, grid, set } = mount(rows(6), { selectionMode: 'multiple' });
    // Selection is driven from `mousedown` on a CELL, as the grid's own selection suite does.
    container
      .querySelector('.sc-row[data-key="r5"] [data-col="a"]')
      ?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    expect(container.querySelector('.sc-row[data-key="r5"]')?.getAttribute('aria-selected')).toBe(
      'true'
    );

    set(rows(4)); // r5 leaves the window while still selected
    expect(container.querySelectorAll('.sc-row[aria-selected="true"]').length).toBe(0);

    grid.destroy();
    container.remove();
  });
});

describe('SolisGrid value formatting (ADR-0034, #182)', () => {
  const MICROS = Date.UTC(2026, 8, 10, 17, 43, 40) * 1000;
  const ROWS: PanelRow[] = [
    { index: 0, key: 'r0', fields: { when: MICROS, px: 12.437500000000002, blob: 'x' } },
  ];
  const rowSource = (): GridRowSource => ({
    rows: () => ROWS,
    total: () => ROWS.length,
    onChange: () => () => undefined,
  });
  const mount = (columns: GridColumn[]): { container: HTMLElement; grid: SolisGrid } => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), { columns });
    return { container, grid };
  };
  const cellText = (container: HTMLElement, columnId: string): string =>
    container.querySelector(`.sc-grid-body [data-col="${columnId}"]`)?.textContent ?? '';

  it('renders a cell by its column TYPE, with nothing else declared', () => {
    // The reported defect at the surface it was reported on: a timestamp column showing its epoch.
    const { container, grid } = mount([
      { id: 'when', title: 'When', type: COLUMN_TYPE.timestamp },
      { id: 'px', title: 'Px', type: COLUMN_TYPE.float64 },
    ]);
    expect(cellText(container, 'when')).not.toBe(String(MICROS));
    expect(cellText(container, 'when')).toMatch(/^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d$/);
    expect(cellText(container, 'px')).toBe('12.4375');
    grid.destroy();
    container.remove();
  });

  it('renders an UNTYPED column exactly as before — a hand-built column list still works', () => {
    // The notification panel builds its columns by hand and has no schema to draw a type from.
    const { container, grid } = mount([{ id: 'px', title: 'Px' }]);
    expect(cellText(container, 'px')).toBe('12.437500000000002');
    grid.destroy();
    container.remove();
  });

  it('copies to the clipboard what the CELL shows, not the carrier', () => {
    // "What a user sees, searches and copies cannot disagree" is the whole reason there is one
    // formatter; a surface reached through a different stringifier is how that stops being true.
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, rowSource(), {
      columns: [{ id: 'when', title: 'When', type: COLUMN_TYPE.timestamp }],
      selectionMode: 'multiple', // a copy needs a selection to copy
    });
    // The CELL, as the selection handler binds it — a mousedown on the row element itself selects
    // nothing, which is why the first version of this test captured no clipboard text at all.
    container
      .querySelector('.sc-row[data-key="r0"] [data-col="when"]')
      ?.dispatchEvent(new MouseEvent('mousedown', { bubbles: true }));
    const root = container.querySelector<HTMLElement>('.sc-grid');
    root?.focus();
    const captured: string[] = [];
    const copy = Object.assign(new Event('copy', { cancelable: true }), {
      clipboardData: {
        setData: (_type: string, value: string): void => {
          captured.push(value);
        },
      },
    });
    root?.dispatchEvent(copy);
    expect(captured[0]).toContain(cellText(container, 'when'));
    expect(captured[0]).not.toContain(String(MICROS));
    grid.destroy();
    container.remove();
  });

  it('resolves ONE formatter per column, not one per cell', () => {
    // A performance property no output can reveal: the grid repaints cells per frame, and an `Intl`
    // instance built per cell would be built tens of thousands of times a second. Counted through the
    // column TYPE read, which is the only input resolution has.
    //
    // MANY rows, and an EXACT count. The first version used one row and asserted "at most 2", which
    // per-cell resolution satisfies just as well — a bound loose enough to hold either way is not a
    // measurement, and it let the mutation through.
    const manyRows: PanelRow[] = Array.from({ length: 40 }, (_, i) => ({
      index: i,
      key: `r${String(i)}`,
      fields: { when: MICROS + i, px: i + 0.5 },
    }));
    let typeReads = 0;
    const columns: GridColumn[] = [
      {
        id: 'when',
        title: 'When',
        get type(): number {
          typeReads += 1;
          return COLUMN_TYPE.timestamp;
        },
      },
      {
        id: 'px',
        title: 'Px',
        get type(): number {
          typeReads += 1;
          return COLUMN_TYPE.float64;
        },
      },
    ];
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(
      container,
      {
        rows: () => manyRows,
        total: () => manyRows.length,
        onChange: () => () => undefined,
      },
      { columns }
    );
    expect(typeReads).toBe(columns.length); // one per column, not forty rows' worth
    const afterMount = typeReads;
    grid.refreshDensity(); // repaints every visible cell
    expect(typeReads).toBe(afterMount);
    // …and re-assigning the column set DOES re-resolve: the formatter's lifetime is the column set's,
    // which is what makes a live metadata update or a fresh schema pick up a changed type.
    grid.setColumns(columns);
    expect(typeReads).toBe(afterMount + columns.length);
    grid.destroy();
    container.remove();
  });
});

/**
 * The chooser gains a filter, a Reset row and a programmatic opener (#230).
 *
 * One chooser with two entry points — the header context menu and the view toolbar's Columns control
 * — deliberately, because a second implementation would drift from this one. It is also the only way
 * back from a view whose columns are all hidden, where there is no header cell to right-click.
 */
describe('SolisGrid column chooser — filter, reset, programmatic open (#230)', () => {
  const many = (n: number): { id: string; title: string }[] =>
    Array.from({ length: n }, (_, i) => ({ id: `c${String(i)}`, title: `Col ${String(i)}` }));

  function build(opts: { count: number; onReset?: () => void }): {
    grid: SolisGrid;
    container: HTMLElement;
  } {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const columns = many(opts.count);
    const grid = new SolisGrid(container, emptySource(), {
      columns,
      columnMenu: columns.map((c) => ({ ...c, hidden: false })),
      onColumnVisibilityChange: () => undefined,
      ...(opts.onReset ? { onColumnsReset: opts.onReset } : {}),
    });
    return { grid, container };
  }

  const menuRows = (): HTMLElement[] => [
    ...document.querySelectorAll<HTMLElement>('.sc-col-menu-item:not(.sc-col-menu-reset)'),
  ];

  it('opens from coordinates, not only from a header right-click', () => {
    const { grid, container } = build({ count: 3 });
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    grid.openColumnChooser(40, 60);
    expect(document.querySelector('.sc-col-menu')).not.toBeNull();
    grid.destroy();
    container.remove();
  });

  it('reports canChooseColumns, so a host can decide whether to offer the control', () => {
    const { grid, container } = build({ count: 3 });
    expect(grid.canChooseColumns()).toBe(true);
    grid.destroy();
    container.remove();

    const bare = document.createElement('div');
    document.body.appendChild(bare);
    const noMenu = new SolisGrid(bare, emptySource(), { columns: [{ id: 'a', title: 'A' }] });
    expect(noMenu.canChooseColumns()).toBe(false);
    noMenu.destroy();
    bare.remove();
  });

  /** The filter is the point of the pattern: a long list is what a header drag cannot handle. */
  it('filters the list by title once the list is long enough to need it', () => {
    const { grid, container } = build({ count: 12 });
    grid.openColumnChooser(10, 10);
    const box = document.querySelector<HTMLInputElement>('.sc-col-menu-search');
    expect(box).not.toBeNull();
    expect(menuRows().filter((r) => !r.hidden)).toHaveLength(12);

    if (box) {
      box.value = 'Col 1';
      box.dispatchEvent(new Event('input'));
    }
    // "Col 1", "Col 10", "Col 11" — a substring match, not a prefix one.
    expect(
      menuRows()
        .filter((r) => !r.hidden)
        .map((r) => r.dataset['col'])
    ).toEqual(['c1', 'c10', 'c11']);
    grid.destroy();
    container.remove();
  });

  /**
   * The filter is the FIRST tab stop when present, so a user must be able to arrow out of it into the
   * list it filters. Found by mutation: making the box unconditional broke four roving-focus tests,
   * which is what sent me looking at what the box does to the keys it sees. Typing is swallowed so a
   * letter does not drive the roving focus; navigation is not.
   */
  it('lets ArrowDown move from the filter into the list', () => {
    const { grid, container } = build({ count: 12 });
    grid.openColumnChooser(10, 10);
    const box = document.querySelector<HTMLInputElement>('.sc-col-menu-search');
    expect(document.activeElement).toBe(box);

    box?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(document.activeElement).not.toBe(box);
    expect(document.activeElement?.closest('.sc-col-menu-item')).not.toBeNull();

    grid.destroy();
    container.remove();
  });

  /** A filter over four rows costs a row and saves nothing (ADR-0027: no control that does nothing). */
  it('omits the filter on a short list', () => {
    const { grid, container } = build({ count: 4 });
    grid.openColumnChooser(10, 10);
    expect(document.querySelector('.sc-col-menu-search')).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('offers Reset only when wired, and closes after firing it', () => {
    const unwired = build({ count: 3 });
    unwired.grid.openColumnChooser(10, 10);
    expect(document.querySelector('.sc-col-menu-reset')).toBeNull();
    unwired.grid.destroy();
    unwired.container.remove();

    let reset = 0;
    const wired = build({
      count: 3,
      onReset: () => {
        reset += 1;
      },
    });
    wired.grid.openColumnChooser(10, 10);
    document.querySelector<HTMLElement>('.sc-col-menu-reset')?.click();
    expect(reset).toBe(1);
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    wired.grid.destroy();
    wired.container.remove();
  });
});

/**
 * Reordering from inside the chooser (#230): a grip for the pointer, Alt+Arrow for the keyboard.
 *
 * The header drag can only reorder what is on screen, and only within a pin region — so a hidden
 * column had no way to be placed, and a wide table's far-apart columns could not be brought together
 * without a horizontal scroll mid-drag. The chooser list is the LOGICAL order, which is the order
 * these operations act on.
 */
describe('SolisGrid column chooser — reorder (#230)', () => {
  /**
   * A host that behaves like the table view: apply the move to the logical order, then re-resolve by
   * calling `setColumns`. That round trip is the thing under test — `setColumns` closes the chooser,
   * so without the reopen a keyboard user would get exactly one move per open.
   */
  function reorderable(count: number): {
    grid: SolisGrid;
    container: HTMLElement;
    order: () => string[];
    moves: { draggedId: string; targetId: string; position: 'before' | 'after' }[];
  } {
    const container = document.createElement('div');
    document.body.appendChild(container);
    let order = Array.from({ length: count }, (_, i) => `c${String(i)}`);
    const moves: { draggedId: string; targetId: string; position: 'before' | 'after' }[] = [];
    const menu = (): { id: string; title: string; hidden: boolean }[] =>
      order.map((id) => ({ id, title: id.toUpperCase(), hidden: false }));
    const grid = new SolisGrid(container, emptySource(), {
      columns: menu().map(({ id, title }) => ({ id, title })),
      columnMenu: menu(),
      onColumnVisibilityChange: () => undefined,
      onColumnReorder: (draggedId, targetId, position) => {
        moves.push({ draggedId, targetId, position });
        const without = order.filter((id) => id !== draggedId);
        const at = without.indexOf(targetId);
        order = [
          ...without.slice(0, position === 'before' ? at : at + 1),
          draggedId,
          ...without.slice(position === 'before' ? at : at + 1),
        ];
        grid.setColumns(
          menu().map(({ id, title }) => ({ id, title })),
          undefined,
          menu()
        );
      },
    });
    return { grid, container, order: () => order, moves };
  }

  const rowOf = (id: string): HTMLElement | null =>
    document.querySelector<HTMLElement>(`.sc-col-menu-item[data-col="${id}"]`);
  const labelOf = (id: string): HTMLElement | null | undefined =>
    rowOf(id)?.querySelector<HTMLElement>('.sc-col-menu-label');
  const altArrow = (id: string, key: 'ArrowUp' | 'ArrowDown'): void => {
    labelOf(id)?.dispatchEvent(new KeyboardEvent('keydown', { key, altKey: true, bubbles: true }));
  };

  /**
   * The whole point of keeping the chooser open: the row WALKS. Two presses, two slots — which only
   * works because the reopen puts focus back on the moved row, so the second press has a target.
   */
  it('walks a column down the list on repeated Alt+ArrowDown', () => {
    const { grid, container, order, moves } = reorderable(4);
    grid.openColumnChooser(10, 10);
    labelOf('c0')?.focus();

    altArrow('c0', 'ArrowDown');
    expect(order()).toEqual(['c1', 'c0', 'c2', 'c3']);
    expect(document.querySelector('.sc-col-menu')).not.toBeNull(); // survived the host's rebuild
    expect(document.activeElement).toBe(labelOf('c0')); // …focused on the row that moved

    altArrow('c0', 'ArrowDown');
    expect(order()).toEqual(['c1', 'c2', 'c0', 'c3']);
    expect(moves).toEqual([
      { draggedId: 'c0', targetId: 'c1', position: 'after' },
      { draggedId: 'c0', targetId: 'c2', position: 'after' },
    ]);
    grid.destroy();
    container.remove();
  });

  it('moves a column up, and does nothing at either end of the list', () => {
    const { grid, container, order, moves } = reorderable(3);
    grid.openColumnChooser(10, 10);

    altArrow('c2', 'ArrowUp');
    expect(order()).toEqual(['c0', 'c2', 'c1']);

    altArrow('c0', 'ArrowUp'); // already first
    altArrow('c1', 'ArrowDown'); // already last
    expect(moves).toHaveLength(1);
    expect(document.querySelector('.sc-col-menu')).not.toBeNull(); // a no-op leaves the chooser alone
    grid.destroy();
    container.remove();
  });

  /**
   * A PLAIN arrow still moves focus and nothing else — the reason the Alt check sits ahead of the
   * roving-focus switch rather than inside it.
   */
  it('leaves plain arrows as focus navigation', () => {
    const { grid, container, order, moves } = reorderable(3);
    grid.openColumnChooser(10, 10);
    labelOf('c0')?.focus();
    labelOf('c0')?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(moves).toEqual([]);
    expect(order()).toEqual(['c0', 'c1', 'c2']);
    expect(document.activeElement).not.toBe(labelOf('c0')); // focus moved, the column did not
    grid.destroy();
    container.remove();
  });

  it('drags a row onto another with the grip, marking the dragged and hovered rows', () => {
    const { grid, container, order, moves } = reorderable(4);
    grid.openColumnChooser(10, 10);
    const grip = rowOf('c0')?.querySelector<HTMLElement>('.sc-col-menu-grip');
    expect(grip).not.toBeNull();
    grip?.dispatchEvent(new MouseEvent('mousedown', { clientY: 0, bubbles: true }));
    rowOf('c2')?.dispatchEvent(new MouseEvent('mousemove', { clientY: 40, bubbles: true }));
    expect(rowOf('c0')?.classList.contains('sc-col-menu-dragging')).toBe(true);
    expect(rowOf('c2')?.classList.contains('sc-col-menu-drop')).toBe(true);

    rowOf('c2')?.dispatchEvent(new MouseEvent('mouseup', { clientY: 40, bubbles: true }));
    // Dragging DOWN drops after the target, so an adjacent drop swaps rather than doing nothing.
    expect(moves).toEqual([{ draggedId: 'c0', targetId: 'c2', position: 'after' }]);
    expect(order()).toEqual(['c1', 'c2', 'c0', 'c3']);
    grid.destroy();
    container.remove();
  });

  it('drops BEFORE the target when dragging up the list', () => {
    const { grid, container, order } = reorderable(4);
    grid.openColumnChooser(10, 10);
    rowOf('c3')
      ?.querySelector<HTMLElement>('.sc-col-menu-grip')
      ?.dispatchEvent(new MouseEvent('mousedown', { clientY: 60, bubbles: true }));
    rowOf('c1')?.dispatchEvent(new MouseEvent('mousemove', { clientY: 20, bubbles: true }));
    rowOf('c1')?.dispatchEvent(new MouseEvent('mouseup', { clientY: 20, bubbles: true }));
    expect(order()).toEqual(['c0', 'c3', 'c1', 'c2']);
    grid.destroy();
    container.remove();
  });

  /** A press that never moves is a press, not a drag — the grip must not reorder on a stray click. */
  it('ignores a grip press that does not move past the threshold', () => {
    const { grid, container, moves } = reorderable(3);
    grid.openColumnChooser(10, 10);
    rowOf('c0')
      ?.querySelector<HTMLElement>('.sc-col-menu-grip')
      ?.dispatchEvent(new MouseEvent('mousedown', { clientY: 10, bubbles: true }));
    rowOf('c1')?.dispatchEvent(new MouseEvent('mousemove', { clientY: 12, bubbles: true })); // 2px
    rowOf('c1')?.dispatchEvent(new MouseEvent('mouseup', { clientY: 12, bubbles: true }));
    expect(moves).toEqual([]);
    expect(rowOf('c1')?.classList.contains('sc-col-menu-drop')).toBe(false);
    grid.destroy();
    container.remove();
  });

  /** ADR-0027: no affordance for something the host has not wired. */
  it('renders no grip and advertises no shortcut when reorder is not wired', () => {
    const container = document.createElement('div');
    document.body.appendChild(container);
    const grid = new SolisGrid(container, emptySource(), {
      columns: [{ id: 'a', title: 'A' }],
      columnMenu: [
        { id: 'a', title: 'A', hidden: false },
        { id: 'b', title: 'B', hidden: false },
      ],
      onColumnVisibilityChange: () => undefined,
    });
    grid.openColumnChooser(10, 10);
    expect(document.querySelector('.sc-col-menu-grip')).toBeNull();
    expect(labelOf('a')?.getAttribute('aria-keyshortcuts')).toBeNull();
    grid.destroy();
    container.remove();
  });

  it('advertises the keyboard move on the row, for a screen reader that cannot see the grip', () => {
    const { grid, container } = reorderable(3);
    grid.openColumnChooser(10, 10);
    expect(labelOf('c0')?.getAttribute('aria-keyshortcuts')).toBe('Alt+ArrowUp Alt+ArrowDown');
    expect(
      document.querySelector<HTMLElement>('.sc-col-menu-grip')?.getAttribute('aria-hidden')
    ).toBe('true');
    grid.destroy();
    container.remove();
  });

  /**
   * A drag interrupted by TEARDOWN must not leave document listeners behind — and the chooser drag's
   * cleanup hangs off `closeColumnMenu`, which `destroy()` happens to call, rather than off `destroy`
   * directly the way the header's two drags do. So the guarantee is real but indirect, which is
   * exactly the kind that a future reordering of `destroy()` breaks silently.
   */
  it('drops a chooser drag’s document listeners when the grid is destroyed mid-drag', () => {
    // The LISTENERS, not a side effect of them. The obvious version of this test dispatched a
    // mousemove + mouseup after `destroy()` and asserted no reorder was emitted — which passes
    // whether or not the handlers are still installed, because the detached menu gives the drop no
    // target. Mutation said so: deleting the cleanup changed nothing. So count the registrations.
    const added: string[] = [];
    const removed: string[] = [];
    const origAdd = document.addEventListener.bind(document);
    const origRemove = document.removeEventListener.bind(document);
    vi.spyOn(document, 'addEventListener').mockImplementation((type, fn, opts) => {
      if (type === 'mousemove' || type === 'mouseup') {
        added.push(type);
      }
      origAdd(type, fn as EventListener, opts);
    });
    vi.spyOn(document, 'removeEventListener').mockImplementation((type, fn, opts) => {
      if (type === 'mousemove' || type === 'mouseup') {
        removed.push(type);
      }
      origRemove(type, fn as EventListener, opts);
    });
    try {
      const { grid, container } = reorderable(3);
      grid.openColumnChooser(10, 10);
      rowOf('c0')
        ?.querySelector<HTMLElement>('.sc-col-menu-grip')
        ?.dispatchEvent(new MouseEvent('mousedown', { clientY: 0, bubbles: true }));
      expect(added).toEqual(['mousemove', 'mouseup']); // the drag is armed

      grid.destroy();
      container.remove();
      expect(removed).toEqual(['mousemove', 'mouseup']); // …and disarmed by the teardown
    } finally {
      vi.restoreAllMocks();
    }
  });

  /**
   * The long list is the only list with a filter, so it is the only list this could break: filter to
   * find a column, move it, and without this the filter is gone and the list is long again.
   */
  it('restores the filter across a reorder reopen', () => {
    const { grid, container } = reorderable(12);
    grid.openColumnChooser(10, 10);
    const box = document.querySelector<HTMLInputElement>('.sc-col-menu-search');
    expect(box).not.toBeNull();
    if (box) {
      box.value = 'c1';
      box.dispatchEvent(new Event('input'));
    }
    const shown = (): (string | undefined)[] =>
      [...document.querySelectorAll<HTMLElement>('.sc-col-menu-item[data-col]')]
        .filter((row) => !row.hidden)
        .map((row) => row.dataset['col']);
    expect(shown()).toEqual(['c1', 'c10', 'c11']);

    altArrow('c1', 'ArrowDown');
    // The move targets the row the LIST SHOWS, so c1 goes past c10 — not past c2, which the filter
    // is hiding. Moving past a hidden neighbour looks like nothing happened, and the user presses
    // again (#230 review). With no filter active the shown neighbour IS the logical one.
    expect(shown()).toEqual(['c10', 'c1', 'c11']);
    // …and the rebuilt chooser still carries the filter, text and effect both.
    expect(document.querySelector<HTMLInputElement>('.sc-col-menu-search')?.value).toBe('c1');
    grid.destroy();
    container.remove();
  });

  /**
   * The roving focus must not walk into rows the filter is hiding (#230 review). In a browser
   * `focus()` on a `display: none` element does nothing, so ArrowDown out of the filter box would
   * look dead until the user had pressed through every excluded row — on the long list, which is the
   * only list that has a filter at all. jsdom computes no layout and focuses a hidden element
   * happily, so it cannot show that symptom; what it CAN show is which element ends up focused,
   * which is the cause.
   */
  it('skips filtered-out rows when arrowing through the chooser', () => {
    const { grid, container } = reorderable(12);
    grid.openColumnChooser(10, 10);
    const box = document.querySelector<HTMLInputElement>('.sc-col-menu-search');
    if (box) {
      box.value = 'c1';
      box.dispatchEvent(new Event('input'));
    }
    // Shown: c1, c10, c11 — so c0 and c2..c9 are hidden and must be skipped, not stepped through.
    expect(document.activeElement).toBe(box);
    box?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
    expect(document.activeElement?.closest<HTMLElement>('.sc-col-menu-item')?.dataset['col']).toBe(
      'c1'
    );
    // …and onward through the SHOWN rows only. Two more presses cross c1's pin toggles into c10.
    const seen = new Set<string>();
    for (let i = 0; i < 6; i += 1) {
      document
        .querySelector<HTMLElement>('.sc-col-menu')
        ?.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowDown', bubbles: true }));
      const col = document.activeElement?.closest<HTMLElement>('.sc-col-menu-item')?.dataset['col'];
      if (col !== undefined) {
        seen.add(col);
      }
    }
    expect([...seen].sort()).toEqual(['c1', 'c10', 'c11']);
    grid.destroy();
    container.remove();
  });

  /**
   * Escape after a reorder returns focus to whatever OPENED the chooser — not to the grid. The reopen
   * builds a fresh menu while the old one is being torn down, so it would otherwise capture `body` as
   * its opener and the fallback would strand focus on the grid root.
   */
  it('keeps the original opener across a reopen, so Escape still returns focus there', () => {
    const { grid, container } = reorderable(3);
    const opener = document.createElement('button');
    document.body.appendChild(opener);
    opener.focus();
    grid.openColumnChooser(10, 10);
    altArrow('c0', 'ArrowDown');
    document
      .querySelector<HTMLElement>('.sc-col-menu')
      ?.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }));
    expect(document.querySelector('.sc-col-menu')).toBeNull();
    expect(document.activeElement).toBe(opener);
    grid.destroy();
    container.remove();
    opener.remove();
  });
});
