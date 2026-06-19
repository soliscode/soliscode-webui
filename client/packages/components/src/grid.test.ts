import { describe, expect, it } from 'vitest';

import type { HeaderRow } from './column-model.js';
import { SolisGrid, computeRange, flashDirection, type GridRowSource } from './grid.js';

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
    expect([...container.querySelectorAll('.sc-grid-header .sc-cell')].map((c) => c.textContent)).toEqual(['A', 'B']);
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
    expect([...container.querySelectorAll('.sc-group-cell')].map((c) => c.textContent)).toEqual(['Quote']);
    grid.destroy();
  });
});
