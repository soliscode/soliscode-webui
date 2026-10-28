import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { depthModel, type DepthModel, type DepthOptions } from './depth-model.js';

function row(fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key: String(fields['price']),
    get: (slot) => fields[slot],
    num: () => undefined,
    time: () => undefined,
  };
}

/** Price descending, as the window delivers: asks 103/102, a gap at 101.5, bids 101/100/99. */
const BOOK: SlotRow[] = [
  row({ symbol: 'X', price: '103', bidSize: 0, askSize: 30 }),
  row({ symbol: 'X', price: '102', bidSize: 0, askSize: 20 }),
  row({ symbol: 'X', price: '101.5', bidSize: 0, askSize: 0 }),
  row({ symbol: 'X', price: '101', bidSize: 10, askSize: 0 }),
  row({ symbol: 'X', price: '100', bidSize: 40, askSize: 0 }),
  row({ symbol: 'X', price: '99', bidSize: 5, askSize: 0 }),
];

const LEVELS: DepthOptions = { range: 'levels', levels: 20, percent: 2 };

function plot(m: DepthModel): Extract<DepthModel, { kind: 'plot' }> {
  if (m.kind !== 'plot') {
    throw new Error(`expected a plot, got ${m.kind}`);
  }
  return m;
}

describe('depthModel: the curves', () => {
  it('sums each side from its best level outward, in ascending price for the axis', () => {
    const m = plot(depthModel(BOOK, LEVELS));
    // Bids: best 101 (10), then 100 (10+40), then 99 (55); listed lowest price first, extended flat to
    // the axis edge, one spread (1) past the outermost bid.
    expect(m.bids).toEqual([
      [98, 55],
      [99, 55],
      [100, 50],
      [101, 10],
    ]);
    // Asks: best 102 (20), then 103 (50), extended to 104.
    expect(m.asks).toEqual([
      [102, 20],
      [103, 50],
      [104, 50],
    ]);
    expect(m.mid).toBe(101.5);
    expect([m.min, m.max]).toEqual([98, 104]);
    expect([m.bestBid, m.bestAsk, m.bidLevels, m.askLevels]).toEqual(['101', '102', 3, 2]);
  });

  it('a gap row (both sizes zero) is no level on either side', () => {
    const m = plot(depthModel(BOOK, LEVELS));
    expect([...m.bids, ...m.asks].map(([p]) => p)).not.toContain(101.5);
  });

  it('the `levels` range keeps the best N per side; the axis is one spread past the outermost shown', () => {
    // One level a side still has a width to draw: a single point would be drawn as nothing (Codex
    // re-review, !485).
    const m = plot(depthModel(BOOK, { ...LEVELS, levels: 1 }));
    expect(m.bids).toEqual([
      [100, 10],
      [101, 10],
    ]);
    expect(m.asks).toEqual([
      [102, 20],
      [103, 20],
    ]);
    expect([m.min, m.max]).toEqual([100, 103]);
  });

  it('axis edges are cleaned of binary noise (15 significant digits)', () => {
    // 100.00 − (100.02 − 100.01) is 99.99000000000001 in binary; ECharts' development build asserts on
    // that edge, so it is cleaned to 99.99.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: '100.03', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: '100.02', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: '100.01', bidSize: 1, askSize: 0 }),
          row({ symbol: 'X', price: '100.00', bidSize: 1, askSize: 0 }),
        ],
        LEVELS
      )
    );
    expect([m.min, m.max]).toEqual([99.99, 100.04]);
  });

  it('a decimal size too small for a number is still a level: its step adds ~0', () => {
    const tiny = `0.${'0'.repeat(400)}1`;
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: '2', bidSize: 0, askSize: tiny }),
          row({ symbol: 'X', price: '1', bidSize: '3', askSize: 0 }),
        ],
        LEVELS
      )
    );
    expect(m.asks).toEqual([
      [2, 0],
      [3, 0],
    ]);
    expect(m.askLevels).toBe(1);
    expect(m.bids).toEqual([
      [0, 3],
      [1, 3],
    ]);
  });

  it('float64 prices and sizes are read as numbers; the labels print them', () => {
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: 10.5, bidSize: 0, askSize: 1.5 }),
          row({ symbol: 'X', price: 10.25, bidSize: 2.25, askSize: 0 }),
        ],
        LEVELS
      )
    );
    expect(m.asks).toEqual([
      [10.5, 1.5],
      [10.75, 1.5],
    ]);
    expect(m.bids).toEqual([
      [10, 2.25],
      [10.25, 2.25],
    ]);
    expect([m.bestBid, m.bestAsk]).toEqual(['10.25', '10.5']);
  });
});

describe('depthModel: the percent range', () => {
  it('spans mid ± percent of the mid, keeps the levels inside, and extends each curve flat to its edge', () => {
    // mid 101.5; 1% is 1.015 → axis 100.485 .. 102.515: bids 101 only, asks 102 only.
    const m = plot(depthModel(BOOK, { range: 'percent', levels: 20, percent: 1 }));
    expect(m.min).toBeCloseTo(100.485, 10);
    expect(m.max).toBeCloseTo(102.515, 10);
    expect(m.bids).toEqual([
      [m.min, 10],
      [101, 10],
    ]);
    expect(m.asks).toEqual([
      [102, 20],
      [m.max, 20],
    ]);
    expect([m.bidLevels, m.askLevels]).toEqual([1, 1]);
  });

  it('ignores the `levels` cap', () => {
    const m = plot(depthModel(BOOK, { range: 'percent', levels: 1, percent: 50 }));
    expect([m.bidLevels, m.askLevels]).toEqual([3, 2]);
  });

  it('a level exactly on the edge is inside, and gets no flat extension', () => {
    // mid 2, 50% → 1 .. 3: the bid at 1 and the ask at 3 sit on the edges.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: '3', bidSize: 0, askSize: 7 }),
          row({ symbol: 'X', price: '1', bidSize: 4, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 50 }
      )
    );
    expect(m.bids).toEqual([[1, 4]]);
    expect(m.asks).toEqual([[3, 7]]);
  });

  it('a spread wider than the range leaves both sides without a curve, but still plots', () => {
    // mid 101.5; 0.1% is 0.1015: no level within it.
    const m = plot(depthModel(BOOK, { range: 'percent', levels: 20, percent: 0.1 }));
    expect(m.bids).toEqual([]);
    expect(m.asks).toEqual([]);
    expect(m.mid).toBe(101.5);
  });

  it('only rounding can leave one side in range: the best levels are equidistant from the mid', () => {
    // Bid 1, ask 5: mid 3, and h = 3 × 0.6666666666666666 = 1.9999999999999998, so mid − h is
    // 1.0000000000000002, above the bid, while mid + h still reaches the ask (Codex design round 2's
    // case). Membership is decided on these raw edges; one curve is drawn, no error.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: '5', bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: '1', bidSize: 3, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 66.66666666666666 }
      )
    );
    expect(m.bids).toEqual([]);
    expect(m.asks.map(([p]) => p)).toContain(5);
  });

  // The drawn axis must enclose every drawn point, with min < max, however the edges were cleaned.
  const encloses = (m: Extract<DepthModel, { kind: 'plot' }>): void => {
    expect(m.min).toBeLessThan(m.max);
    for (const [p] of [...m.bids, ...m.asks]) {
      expect(p).toBeGreaterThanOrEqual(m.min);
      expect(p).toBeLessThanOrEqual(m.max);
    }
  };

  it('cleaned edges round outward: they never cut off a level kept on the raw edges', () => {
    // Codex design round 5: nearest rounding at 15 digits moved an edge inside a kept level.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: 5.000000000000004, bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: 1.000000000000004, bidSize: 3, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 66.66666666666656 }
      )
    );
    encloses(m);
    // And still clean (15 significant digits), not the raw noisy edge: the outward step found one.
    for (const edge of [m.min, m.max]) {
      expect(Number(edge.toPrecision(15))).toBe(edge);
    }
  });

  it('the mirror image on the bid side: the lower percent edge rounds outward too', () => {
    // Codex's round-5 case reflected through zero: the noisy edge is now the lower one.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: -1.000000000000004, bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: -5.000000000000004, bidSize: 3, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 66.66666666666656 }
      )
    );
    encloses(m);
  });

  it('asks are kept by the RAW upper edge, not the drawn (cleaned) one', () => {
    // Codex's book plus an ask at 5.000000000000005: above the raw upper edge (5.000000000000004) but
    // below the drawn one (5.00000000000001). It is outside the range, so one ask level, not two.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: 5.000000000000005, bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: 5.000000000000004, bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: 1.000000000000004, bidSize: 3, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 66.66666666666656 }
      )
    );
    expect(m.askLevels).toBe(1);
    encloses(m);
  });

  it('adjacent large prices: the cleaned levels-range edges stay apart (min < max)', () => {
    // 1e20 and the next float up (1e20 + 16384): nearest cleaning took both margins to 1e20.
    const next = 1e20 + 16384;
    expect(next).toBeGreaterThan(1e20);
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: next, bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: 1e20, bidSize: 3, askSize: 0 }),
        ],
        LEVELS
      )
    );
    encloses(m);
  });

  it('cleaned edges enclose the drawn points across a sweep of noisy books', () => {
    // Prices with float noise at many magnitudes, in both ranges.
    for (const scale of [1e-9, 1e-3, 1, 100.01, 12345.678, 1e9, 1e15, 1e20]) {
      for (const percent of [0.01, 1, 33.333333333333336, 66.66666666666656]) {
        const bid = scale * 1.000000000000004;
        const ask = scale * 1.000000000000012 + scale * 0.01;
        const rows = [
          row({ symbol: 'X', price: ask * 1.1, bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: ask, bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: bid, bidSize: 3, askSize: 0 }),
          row({ symbol: 'X', price: bid * 0.9, bidSize: 4, askSize: 0 }),
        ];
        encloses(plot(depthModel(rows, { range: 'percent', levels: 20, percent })));
        encloses(plot(depthModel(rows, LEVELS)));
      }
    }
  });

  it('a mid of 0 has no percentage width: the levels range is used', () => {
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: '1', bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: '-1', bidSize: 3, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 5 }
      )
    );
    // The levels range: one spread (2) past the outermost levels.
    expect([m.min, m.max]).toEqual([-3, 3]);
    expect(m.bids).toEqual([
      [-3, 3],
      [-1, 3],
    ]);
  });

  it('a negative mid still spans a positive width', () => {
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: '-9', bidSize: 0, askSize: 2 }),
          row({ symbol: 'X', price: '-11', bidSize: 3, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 50 }
      )
    );
    expect([m.min, m.max]).toEqual([-15, -5]);
  });
});

describe('depthModel: unplottable, never a wrong scale', () => {
  it('a size that overflows a number', () => {
    const huge = '9'.repeat(400);
    const m = depthModel(
      [
        row({ symbol: 'X', price: '2', bidSize: 0, askSize: huge }),
        row({ symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('a cumulative sum that overflows, though each size is finite', () => {
    const m = depthModel(
      [
        row({ symbol: 'X', price: '3', bidSize: 0, askSize: 1e308 }),
        row({ symbol: 'X', price: '2', bidSize: 0, askSize: 1e308 }),
        row({ symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('a price that is not a plain decimal, even one outside the levels shown', () => {
    for (const bad of ['1e3', '', 'abc', '0x10']) {
      const m = depthModel(
        [
          row({ symbol: 'X', price: '3', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: '2', bidSize: 2, askSize: 0 }),
          row({ symbol: 'X', price: bad, bidSize: 2, askSize: 0 }),
        ],
        { ...LEVELS, levels: 1 }
      );
      expect(m.kind, bad).toBe('unplottable');
    }
  });

  it('a non-finite float64 price', () => {
    const m = depthModel(
      [
        row({ symbol: 'X', price: Number.POSITIVE_INFINITY, bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: 1, bidSize: 2, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('an axis whose two finite edges are an infinite distance apart', () => {
    // Bid -4e307, ask 4e307: the margin (one spread, 8e307) gives finite edges ±1.2e308, whose span
    // overflows. (±1.7e308 no longer reaches the span check: its margin overflows first.)
    const m = depthModel(
      [
        row({ symbol: 'X', price: 4e307, bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: -4e307, bidSize: 2, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('an edge with no clean value near the largest number keeps its raw value, and plots', () => {
    // Ask MAX − 2·2^971, bid MAX − 3·2^971: max = MAX − 2^971, which toPrecision(15) rounds to
    // Infinity, and so does the outward step; the raw (finite) edge is kept.
    const ulp = 2 ** 971;
    const ask = Number.MAX_VALUE - 2 * ulp;
    const bid = Number.MAX_VALUE - 3 * ulp;
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: ask, bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: bid, bidSize: 2, askSize: 0 }),
        ],
        LEVELS
      )
    );
    expect(m.max).toBe(Number.MAX_VALUE - ulp);
  });

  it('rows outside the price-descending contract can give a reversed axis: refused by min < max', () => {
    // Asks 3 and 2, then bids 1 and 10 (not descending): levels low = 10 − spread > high = 3 + spread.
    // Within the contract min < max cannot fail; outside it, this is the check that refuses.
    const m = depthModel(
      [
        row({ symbol: 'X', price: '3', bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
        row({ symbol: 'X', price: '10', bidSize: 1, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('a locked book (best bid = best ask): no spread, no valid axis', () => {
    const m = depthModel(
      [
        row({ symbol: 'X', price: '2', bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: '1', bidSize: 3, askSize: 4 }),
      ],
      { ...LEVELS, levels: 1 }
    );
    // Levels 1: the best ask is 1 too (asks are best first: 1, then 2), so bid 1 = ask 1.
    expect(m.kind).toBe('unplottable');
  });

  it('a crossed one-level book would reverse the axis', () => {
    // Price descending: a bid at 2 above an ask at 1.
    const m = depthModel(
      [
        row({ symbol: 'X', price: '2', bidSize: 3, askSize: 0 }),
        row({ symbol: 'X', price: '1', bidSize: 0, askSize: 4 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('a crossed book whose axis would still be valid (several levels a side): refused by bid < ask', () => {
    // Price descending: bids 3 and 1, asks 2 and 4. Levels: min 1 (lowest bid), max 4 (highest ask),
    // a valid-looking axis, but the best bid 3 is above the best ask 2.
    const m = depthModel(
      [
        row({ symbol: 'X', price: '4', bidSize: 0, askSize: 5 }),
        row({ symbol: 'X', price: '3', bidSize: 7, askSize: 0 }),
        row({ symbol: 'X', price: '2', bidSize: 0, askSize: 6 }),
        row({ symbol: 'X', price: '1', bidSize: 8, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
    // The same in the percent range.
    expect(
      depthModel(
        [
          row({ symbol: 'X', price: '4', bidSize: 0, askSize: 5 }),
          row({ symbol: 'X', price: '3', bidSize: 7, askSize: 0 }),
          row({ symbol: 'X', price: '2', bidSize: 0, askSize: 6 }),
          row({ symbol: 'X', price: '1', bidSize: 8, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 50 }
      ).kind
    ).toBe('unplottable');
  });

  it('a plain-decimal price that overflows a number', () => {
    const m = depthModel(
      [
        row({ symbol: 'X', price: '9'.repeat(400), bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: '1', bidSize: 2, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('two finite prices whose sum overflows still have a finite mid: plotted', () => {
    // 1e308 + 0.95e308 overflows; halved first, the mid is 0.975e308, and the margin (one spread,
    // 0.05e308) keeps the edges finite.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: 1e308, bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: 0.95e308, bidSize: 2, askSize: 0 }),
        ],
        LEVELS
      )
    );
    expect(m.mid / 0.975e308).toBeCloseTo(1, 12);
  });

  it('a percent range whose edge overflows', () => {
    const m = depthModel(
      [
        row({ symbol: 'X', price: 1e308, bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: 0.9e308, bidSize: 2, askSize: 0 }),
      ],
      { range: 'percent', levels: 20, percent: 100 }
    );
    // mid 0.95e308; mid + h overflows.
    expect(m.kind).toBe('unplottable');
  });

  it('the same book in the levels range is plotted: the half-width alone never refuses it', () => {
    // Its margin (one spread, 0.1e308) keeps the edges finite.
    const m = depthModel(
      [
        row({ symbol: 'X', price: 1e308, bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: 0.9e308, bidSize: 2, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('plot');
  });

  it('a levels-range margin that overflows', () => {
    // A spread of 0.7e308 past an ask of 1.7e308 is beyond the largest number.
    const m = depthModel(
      [
        row({ symbol: 'X', price: 1.7e308, bidSize: 0, askSize: 1 }),
        row({ symbol: 'X', price: 1e308, bidSize: 2, askSize: 0 }),
      ],
      LEVELS
    );
    expect(m.kind).toBe('unplottable');
  });

  it('a half-width whose product |mid| × percent would overflow, though h is finite, still plots', () => {
    // mid 1e307 at 50%: 1e307 × 50 overflows, but h = 1e307 × 0.5 = 5e306.
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: 1.1e307, bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: 0.9e307, bidSize: 2, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 50 }
      )
    );
    expect(m.min / 5e306).toBeCloseTo(1, 12);
    expect(m.max / 1.5e307).toBeCloseTo(1, 12);
  });

  it('a percent half-width that underflows to 0 at a non-zero mid falls back to the levels range', () => {
    const m = plot(
      depthModel(
        [
          row({ symbol: 'X', price: 1e-323, bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: 5e-324, bidSize: 2, askSize: 0 }),
        ],
        { range: 'percent', levels: 20, percent: 0.01 }
      )
    );
    // The levels range: one spread (5e-324) past each outermost level.
    expect([m.min, m.max]).toEqual([0, 1.5e-323]);
  });

  it('a one-sided book (unreachable after the draw rule) is unplottable, not half a chart', () => {
    expect(
      depthModel([row({ symbol: 'X', price: '1', bidSize: 2, askSize: 0 })], LEVELS).kind
    ).toBe('unplottable');
    expect(depthModel([], LEVELS).kind).toBe('unplottable');
  });
});
