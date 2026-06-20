import { describe, expect, it } from 'vitest';

import {
  MIN_COLUMN_WIDTH,
  hideColumn,
  parseGridViewState,
  reorderColumns,
  resizeColumn,
  showColumn,
} from './grid-view-state.js';

describe('hideColumn / showColumn', () => {
  it('hides a column and normalizes columnOrder to the full order (so its position is kept)', () => {
    const next = hideColumn({}, 'b', ['a', 'b', 'c']);
    expect(next.hidden).toEqual(['b']);
    expect(next.columnOrder).toEqual(['a', 'b', 'c']); // full order persisted, incl. the hidden id
  });

  it('does not duplicate an already-hidden id and preserves other state', () => {
    const next = hideColumn({ hidden: ['b'], columnWidths: { a: 80 } }, 'b', ['a', 'b']);
    expect(next.hidden).toEqual(['b']);
    expect(next.columnWidths).toEqual({ a: 80 });
  });

  it('shows a hidden column (position restored from the full columnOrder)', () => {
    const hiddenState = hideColumn({}, 'b', ['a', 'b', 'c']);
    const shown = showColumn(hiddenState, 'b');
    expect(shown.hidden).toEqual([]);
    expect(shown.columnOrder).toEqual(['a', 'b', 'c']); // b still positioned between a and c
  });
});

describe('reorderColumns', () => {
  it('sets columnOrder to the new visible order', () => {
    expect(reorderColumns({}, ['c', 'a', 'b']).columnOrder).toEqual(['c', 'a', 'b']);
  });

  it('preserves the rest of the state', () => {
    const next = reorderColumns({ columnWidths: { a: 80 } }, ['b', 'a']);
    expect(next.columnWidths).toEqual({ a: 80 });
    expect(next.columnOrder).toEqual(['b', 'a']);
  });

  it('re-inserts a previously-hidden column after the visible column it followed', () => {
    // previous order [a,b,c] with b hidden (not in the new visible order); reordered to [c,a].
    const next = reorderColumns({ columnOrder: ['a', 'b', 'c'] }, ['c', 'a']);
    expect(next.columnOrder).toEqual(['c', 'a', 'b']); // b stays after a (its old predecessor)
  });

  it('re-inserts a leading hidden column at the start', () => {
    const next = reorderColumns({ columnOrder: ['h', 'a', 'b'] }, ['b', 'a']); // h hidden, was first
    expect(next.columnOrder).toEqual(['h', 'b', 'a']);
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
    const next = resizeColumn({ columnWidths: { a: 80 }, sort: [{ column: 'a', dir: 'asc' }] }, 'b', 60);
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
      hidden: ['c', 7],
      pinned: { a: 'left', b: null, c: 'nope', d: 'right' },
      sort: [{ column: 'a', dir: 'desc' }, { column: '', dir: 'asc' }, { dir: 'asc' }, 5],
    });
    expect(state).toEqual({
      columnOrder: ['a', 'b'],
      columnWidths: { a: 100, d: 50 },
      hidden: ['c'],
      pinned: { a: 'left', b: null, d: 'right' },
      sort: [{ column: 'a', dir: 'desc' }],
    });
  });

  it('omits empty column-layout fields (columnOrder/columnWidths/hidden/pinned) entirely', () => {
    expect(parseGridViewState({ columnOrder: [], columnWidths: {}, hidden: [], pinned: {} })).toEqual({});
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
});
