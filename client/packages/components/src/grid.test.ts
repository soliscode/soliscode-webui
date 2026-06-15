import { describe, expect, it } from 'vitest';

import { computeRange, flashDirection } from './grid.js';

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
