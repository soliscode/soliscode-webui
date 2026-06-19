import { describe, expect, it } from 'vitest';

import { parseGridViewState } from './grid-view-state.js';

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
