import { describe, expect, it } from 'vitest';

import {
  resetColumns,
  MIN_COLUMN_WIDTH,
  hideColumn,
  moveColumn,
  parseGridViewState,
  resizeColumn,
  setColumnPin,
  showColumn,
} from './grid-view-state.js';

describe('setColumnPin', () => {
  it('pins left/right and unpins (null), preserving other state', () => {
    const left = setColumnPin({ columnWidths: { a: 80 } }, 'a', 'left');
    expect(left.pinned).toEqual({ a: 'left' });
    expect(left.columnWidths).toEqual({ a: 80 });
    const right = setColumnPin(left, 'a', 'right'); // switch side
    expect(right.pinned).toEqual({ a: 'right' });
    const unpinned = setColumnPin(right, 'a', null); // explicit unpin (overrides a metadata pin)
    expect(unpinned.pinned).toEqual({ a: null });
  });

  it('merges with existing overrides and stores a prototype-polluting id as data', () => {
    const next = setColumnPin({ pinned: { a: 'left' } }, '__proto__', 'right');
    expect(next.pinned?.['a']).toBe('left');
    expect(next.pinned?.['__proto__']).toBe('right');
    expect(Object.getPrototypeOf({})).toBe(Object.prototype); // no pollution
  });
});

describe('hideColumn / showColumn', () => {
  it('hides a column and normalizes columnOrder to the full order (so its position is kept)', () => {
    const next = hideColumn({}, 'b', ['a', 'b', 'c']);
    expect(next.hidden).toEqual({ b: true });
    expect(next.columnOrder).toEqual(['a', 'b', 'c']); // full order persisted, incl. the hidden id
  });

  it('re-hiding is idempotent and preserves other state', () => {
    const next = hideColumn({ hidden: { b: true }, columnWidths: { a: 80 } }, 'b', ['a', 'b']);
    expect(next.hidden).toEqual({ b: true });
    expect(next.columnWidths).toEqual({ a: 80 });
  });

  it('shows a hidden column (position restored from the full columnOrder)', () => {
    const hiddenState = hideColumn({}, 'b', ['a', 'b', 'c']);
    const shown = showColumn(hiddenState, 'b');
    // `false`, NOT absent (#230): absent means "untouched", which falls back to the metadata default —
    // so showing a column the author declared `hidden` has to record the choice, or it would not
    // survive a remount. This is the whole reason the field is a map rather than a list of ids.
    expect(shown.hidden).toEqual({ b: false });
    expect(shown.columnOrder).toEqual(['a', 'b', 'c']); // b still positioned between a and c
  });
});

describe('moveColumn', () => {
  const order = ['a', 'b', 'c', 'd'];

  it('moves a column before the target', () => {
    expect(moveColumn({}, order, 'd', 'b', 'before').columnOrder).toEqual(['a', 'd', 'b', 'c']);
  });

  it('moves a column after the target', () => {
    expect(moveColumn({}, order, 'a', 'c', 'after').columnOrder).toEqual(['b', 'c', 'a', 'd']);
  });

  it('carries hidden columns along untouched (they stay in the logical order)', () => {
    // b is hidden but still in the logical order; moving a after c leaves b in place.
    expect(moveColumn({ hidden: { b: true } }, order, 'a', 'c', 'after').columnOrder).toEqual([
      'b',
      'c',
      'a',
      'd',
    ]);
  });

  it('is a no-op for an absent or equal id (state unchanged)', () => {
    const state = { columnOrder: ['x'] };
    expect(moveColumn(state, order, 'a', 'a', 'before')).toBe(state);
    expect(moveColumn(state, order, 'zzz', 'b', 'before')).toBe(state);
  });

  it('preserves the rest of the state', () => {
    const next = moveColumn({ columnWidths: { a: 80 } }, order, 'a', 'b', 'after');
    expect(next.columnWidths).toEqual({ a: 80 });
  });
});

describe('resizeColumn', () => {
  it('sets a column width, rounding, and returns a new state', () => {
    expect(resizeColumn({}, 'price', 123.6).columnWidths).toEqual({ price: 124 });
  });

  it('clamps to the minimum width', () => {
    expect(resizeColumn({}, 'a', 5).columnWidths).toEqual({ a: MIN_COLUMN_WIDTH });
  });

  it('preserves other column widths and the rest of the state', () => {
    const next = resizeColumn(
      { columnWidths: { a: 80 }, sort: [{ column: 'a', dir: 'asc' }] },
      'b',
      60
    );
    expect(next.columnWidths).toEqual({ a: 80, b: 60 });
    expect(next.sort).toEqual([{ column: 'a', dir: 'asc' }]);
  });

  it('stores a prototype-named column id as data, not a prototype mutation', () => {
    const next = resizeColumn({}, '__proto__', 90);
    expect(Object.getPrototypeOf(next.columnWidths)).toBe(null);
    expect(next.columnWidths?.['__proto__']).toBe(90);
  });
});

describe('parseGridViewState', () => {
  it('returns empty for non-objects', () => {
    expect(parseGridViewState(null)).toEqual({});
    expect(parseGridViewState('x')).toEqual({});
    expect(parseGridViewState(42)).toEqual({});
  });

  it('parses each field defensively, dropping malformed entries', () => {
    const state = parseGridViewState({
      columnOrder: ['a', 'b', '', 3],
      columnWidths: { a: 100, b: 'wide', c: Number.NaN, d: 50 },
      hidden: { c: true, d: 'yes', e: 1 },
      pinned: { a: 'left', b: null, c: 'nope', d: 'right' },
      sort: [{ column: 'a', dir: 'desc' }, { column: '', dir: 'asc' }, { dir: 'asc' }, 5],
    });
    expect(state).toEqual({
      columnOrder: ['a', 'b'],
      columnWidths: { a: 100, d: 50 },
      hidden: { c: true },
      pinned: { a: 'left', b: null, d: 'right' },
      sort: [{ column: 'a', dir: 'desc' }],
    });
  });

  /**
   * The LEGACY shape still parses (#230). `hidden` was a flat array of hidden ids before it became an
   * override map, view state carries no version to migrate on, and those documents are in persisted
   * workspaces right now — so an array reads as "these ids hidden, everything else untouched", which
   * is exactly what it meant when there was no metadata default to fall back to.
   */
  it('reads the legacy hidden array as hidden-ids-only overrides', () => {
    expect(parseGridViewState({ hidden: ['b', 'c'] }).hidden).toEqual({ b: true, c: true });
    // ...with the same defensiveness the array shape always had.
    expect(parseGridViewState({ hidden: ['b', '', 7] }).hidden).toEqual({ b: true });
  });

  it('omits empty column-layout fields (columnOrder/columnWidths/hidden/pinned) entirely', () => {
    expect(
      parseGridViewState({ columnOrder: [], columnWidths: {}, hidden: {}, pinned: {} })
    ).toEqual({});
  });

  it('preserves an explicit empty sort (user cleared it) as distinct from an absent sort', () => {
    expect(parseGridViewState({ sort: [] })).toEqual({ sort: [] });
    expect(parseGridViewState({})).toEqual({});
  });

  it('defaults an unknown sort dir to asc', () => {
    expect(parseGridViewState({ sort: [{ column: 'a', dir: 'sideways' }] })).toEqual({
      sort: [{ column: 'a', dir: 'asc' }],
    });
  });

  it('parses a structured user filter defensively, omitting a corrupt one', () => {
    expect(
      parseGridViewState({ filter: { clauses: [{ column: 'price', op: 'gte', values: ['100'] }] } })
    ).toEqual({ filter: { clauses: [{ column: 'price', op: 'gte', values: ['100'] }] } });
    expect(
      parseGridViewState({ filter: { clauses: [{ column: 'a', op: 'nope', values: ['x'] }] } })
    ).toEqual({});
    expect(parseGridViewState({ filter: 'garbage' })).toEqual({});
    expect(parseGridViewState({})).toEqual({});
  });

  it('parses expandedKeys defensively, dropping non-strings; omits an empty/absent list', () => {
    expect(parseGridViewState({ expandedKeys: ['a', 'a-1', '', 5] })).toEqual({
      expandedKeys: ['a', 'a-1'],
    });
    expect(parseGridViewState({ expandedKeys: [] })).toEqual({});
    expect(parseGridViewState({ expandedKeys: 'a' })).toEqual({});
    expect(parseGridViewState({})).toEqual({});
  });
});

/**
 * "Reset columns" (tables.md T12, unimplemented until #230) restores the metadata-declared layout.
 */
describe('resetColumns', () => {
  const full = {
    columnOrder: ['b', 'a'],
    columnWidths: { a: 80 },
    hidden: { a: true, b: false },
    pinned: { a: 'left' as const },
    sort: [{ column: 'a', dir: 'asc' as const }],
    filter: { clauses: [{ column: 'a', op: 'eq' as const, values: ['x'] }] },
    search: 'AAPL',
    expandedKeys: ['r1'],
  };

  it('drops every column-layout override', () => {
    const reset = resetColumns(full);
    expect(reset.columnOrder).toBeUndefined();
    expect(reset.columnWidths).toBeUndefined();
    expect(reset.hidden).toBeUndefined();
    expect(reset.pinned).toBeUndefined();
  });

  /**
   * ...and NOTHING else. A user resetting their columns has said nothing about what they were looking
   * at; clearing their filter or search would be a second, unasked-for action under one label.
   */
  it('leaves query and navigation state alone', () => {
    expect(resetColumns(full)).toEqual({
      sort: full.sort,
      filter: full.filter,
      search: full.search,
      expandedKeys: full.expandedKeys,
    });
  });

  /**
   * REMOVED, not materialised. Writing the declared values back would record them as the user's own
   * choice — which is what an override map means — so a later republish could never move a column the
   * reset had touched. "Reset" has to mean "untouched".
   */
  it('removes the maps rather than writing the defaults into them', () => {
    expect(Object.hasOwn(resetColumns(full), 'hidden')).toBe(false);
    expect(Object.hasOwn(resetColumns(full), 'pinned')).toBe(false);
  });

  it('is a no-op on a state that has no overrides', () => {
    expect(resetColumns({ search: 'x' })).toEqual({ search: 'x' });
  });
});
