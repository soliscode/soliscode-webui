import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { isPlainDecimal, isPositiveDecimal } from './decimal.js';
import { MAX_PRICE_LENGTH, bookModel, decimalDiff, priceText } from './order-book-model.js';

function row(key: string, fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key,
    get: (slot) => fields[slot],
    num: (slot) => {
      const v = fields[slot];
      const n = typeof v === 'number' ? v : typeof v === 'string' ? Number(v) : NaN;
      return Number.isFinite(n) ? n : undefined;
    },
    time: () => undefined,
  };
}

/** A book in the window's order (price desc): asks above, a gap, bids below. */
const BOOK = [
  row('a3', { symbol: 'X', price: '100.05', bidSize: 0, askSize: 300, askOrders: 3 }),
  row('a2', { symbol: 'X', price: '100.04', bidSize: 0, askSize: 200, askOrders: 2 }),
  row('a1', { symbol: 'X', price: '100.03', bidSize: 0, askSize: 100, askOrders: 1 }),
  row('gap', { symbol: 'X', price: '100.02', bidSize: 0, askSize: 0 }),
  row('b1', { symbol: 'X', price: '100.01', bidSize: 400, askSize: 0, bidOrders: 4 }),
  row('b2', { symbol: 'X', price: '100.00', bidSize: 500, askSize: 0, bidOrders: 5 }),
];

const BOTH = { bid: true, ask: true };
const NONE = { bid: false, ask: false };

describe('decimalDiff: exact on decimal strings', () => {
  it.each([
    ['100.03', '100.01', '0.02'],
    ['100.10', '100.0', '0.10'],
    ['100', '99.5', '0.5'],
    ['1', '2', '-1'],
    ['0.1', '0.3', '-0.2'],
    ['5', '5', '0'],
    ['-1.5', '-2', '0.5'],
  ])('%s − %s = %s', (a, b, expected) => {
    expect(decimalDiff(a, b)).toBe(expected);
  });

  it('is undefined for anything but a plain decimal', () => {
    for (const bad of ['1e3', 'abc', '1.', '.5', '-', '', '1.2.3', '1 ', '+1', '--1', '1-']) {
      expect(decimalDiff(bad, '1'), bad).toBeUndefined();
      expect(decimalDiff('1', bad), bad).toBeUndefined();
    }
  });

  it('a price longer than MAX_PRICE_LENGTH leaves the spread blank; at the limit it is computed', () => {
    const atLimit = `1${'0'.repeat(MAX_PRICE_LENGTH - 1)}`;
    expect(decimalDiff(atLimit, '1')).toBe('9'.repeat(MAX_PRICE_LENGTH - 1));
    expect(decimalDiff(`${atLimit}0`, '1')).toBeUndefined();
    expect(decimalDiff('1', `${atLimit}0`)).toBeUndefined();
  });

  it('hostile feed values cost linear time: the scans grow ~32x for 32x the input, not ~1000x (measured)', () => {
    // A ratio, not an absolute bound: the full parallel suite slows everything ~400x (a 3 ms scan took
    // 1.2 s there). The bound (180x) sits ~5x above linear (32x) and ~5x below the quadratic mutant
    // (`s.slice(0, i).includes(...)` in isPlainDecimal: 263x measured for 16x the input, so ~1000x
    // here). A wall-clock 24x bound on 8x the input flaked at 50x under load (!484). Small and large runs
    // alternate, so a load spike lands on both, and each size takes its fastest of seven.
    // CPU time, not wall time: under load a short run fits in one time slice while a long one is
    // preempted many times, which skewed a wall-clock ratio to 230x for linear code (!484).
    const time = (f: () => void): number => {
      const t = process.cpuUsage();
      f();
      const used = process.cpuUsage(t);
      return (used.user + used.system) / 1000;
    };
    const scans = (n: number): (() => void) => {
      const nearMiss = `${'1'.repeat(n / 2)}.${'2'.repeat(n / 2)}x`;
      const huge = '9'.repeat(n);
      const zeros = '0'.repeat(n);
      return () => {
        expect(isPlainDecimal(nearMiss)).toBe(false);
        expect(isPositiveDecimal(huge)).toBe(true);
        expect(isPositiveDecimal(zeros)).toBe(false);
        expect(decimalDiff(nearMiss, '1')).toBeUndefined(); // the length cap answers first
      };
    };
    const smallRun = scans(12_500);
    const largeRun = scans(400_000);
    let small = Infinity;
    let large = Infinity;
    for (let r = 0; r < 7; r++) {
      small = Math.min(small, time(smallRun));
      large = Math.min(large, time(largeRun));
    }
    expect(large).toBeLessThan(180 * small + 5);
  });
});

describe('priceText', () => {
  it('keeps a decimal string as sent and prints a number', () => {
    expect(priceText('100.10')).toBe('100.10');
    expect(priceText(42)).toBe('42');
    expect(priceText(Number.NaN)).toBeUndefined();
    expect(priceText(true)).toBeUndefined();
  });
});

describe('bookModel', () => {
  it('puts the best levels first on each side, skips gap rows, and computes the spread', () => {
    const m = bookModel(BOOK, 10, 'level', BOTH);
    expect(m.bids.map((l) => l.price)).toEqual(['100.01', '100.00']);
    expect(m.asks.map((l) => l.price)).toEqual(['100.03', '100.04', '100.05']);
    expect(m.spread).toBe('0.02');
    expect(m.bids.map((l) => l.orders)).toEqual([4, 5]);
    expect(m.asks.map((l) => l.orders)).toEqual([1, 2, 3]);
  });

  it('keeps at most `levels` per side', () => {
    const m = bookModel(BOOK, 1, 'level', NONE);
    expect(m.bids.map((l) => l.price)).toEqual(['100.01']);
    expect(m.asks.map((l) => l.price)).toEqual(['100.03']);
    expect(m.asks[0]?.orders).toBeUndefined();
  });

  it('level bars scale each size to the largest shown on either side', () => {
    const m = bookModel(BOOK, 10, 'level', NONE);
    expect(m.bids.map((l) => l.bar)).toEqual([0.8, 1]);
    expect(m.asks.map((l) => l.bar)).toEqual([0.2, 0.4, 0.6]);
  });

  it('cumulative bars run from the best level outward', () => {
    const m = bookModel(BOOK, 10, 'cumulative', NONE);
    // bids 400, 900; asks 100, 300, 600: the largest is 900.
    expect(m.bids.map((l) => l.bar)).toEqual([400 / 900, 1]);
    expect(m.asks.map((l) => l.bar)).toEqual([100 / 900, 300 / 900, 600 / 900]);
  });

  it('no bars when they are off', () => {
    const m = bookModel(BOOK, 10, 'none', NONE);
    expect([...m.bids, ...m.asks].every((l) => l.bar === 0)).toBe(true);
  });

  it('a numeric price still gives a spread', () => {
    const m = bookModel(
      [
        row('a', { symbol: 'X', price: 101, bidSize: 0, askSize: 1 }),
        row('b', { symbol: 'X', price: 99, bidSize: 1, askSize: 0 }),
      ],
      10,
      'level',
      NONE
    );
    expect(m.spread).toBe('2');
  });

  it('decimal sizes are judged exactly: a tiny one is a level, shown as sent', () => {
    const tiny = `0.${'0'.repeat(400)}1`;
    const m = bookModel(
      [
        row('a', { symbol: 'X', price: '2', bidSize: '0', askSize: tiny }),
        row('b', { symbol: 'X', price: '1', bidSize: '0.5', askSize: '0.000' }),
      ],
      10,
      'level',
      NONE
    );
    expect(m.asks.map((l) => l.sizeText)).toEqual([tiny]);
    expect(m.bids.map((l) => l.sizeText)).toEqual(['0.5']);
  });

  it('a tiny float64 size shows its digits, not "0"', () => {
    const m = bookModel(
      [
        row('a', { symbol: 'X', price: '2', bidSize: 0, askSize: 0.0004 }),
        row('b', { symbol: 'X', price: '1', bidSize: 1, askSize: 0 }),
      ],
      10,
      'level',
      NONE
    );
    expect(m.asks[0]?.sizeText).toMatch(/^0[.,]0004$/);
  });

  it('a float64 size below 1e-20 is shown in scientific notation, never as "0" (Codex !484)', () => {
    const m = bookModel(
      [
        row('a', { symbol: 'X', price: '2', bidSize: 0, askSize: 1e-21 }),
        row('b', { symbol: 'X', price: '1', bidSize: 1.5e-7, askSize: 0 }),
      ],
      10,
      'level',
      NONE
    );
    expect(m.asks[0]?.sizeText).toMatch(/^1E-21$/);
    expect(m.bids[0]?.sizeText).toMatch(/^1[.,]5E-7$/);
  });

  it('a size that overflows a number keeps its level and text, and turns the bars off', () => {
    const huge = '9'.repeat(400);
    const m = bookModel(
      [
        row('a', { symbol: 'X', price: '2', bidSize: '0', askSize: huge }),
        row('b', { symbol: 'X', price: '1', bidSize: '3', askSize: '0' }),
      ],
      10,
      'level',
      NONE
    );
    expect(m.asks.map((l) => l.sizeText)).toEqual([huge]);
    expect([...m.bids, ...m.asks].map((l) => l.bar)).toEqual([0, 0]);
  });

  it('each side reads its own order slot', () => {
    const m = bookModel(BOOK, 10, 'level', { bid: true, ask: false });
    expect(m.bids.map((l) => l.orders)).toEqual([4, 5]);
    expect(m.asks.every((l) => l.orders === undefined)).toBe(true);
  });
});
