import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { exact, toText, type Exact } from './exact.js';
import {
  INITIAL_CENTER,
  band,
  cellText,
  centered,
  deriveTick,
  disarms,
  ladderBook,
  pageTicks,
  priceLabel,
  priorGrid,
  recenter,
  rowsShown,
  scrolled,
  shownPrices,
  tickOption,
  wheelTicks,
  type Layout,
} from './ladder-model.js';

const e = (v: string): Exact => {
  const x = exact(v);
  if (x === undefined) throw new Error(v);
  return x;
};
function must<T>(x: T | undefined): T {
  if (x === undefined) throw new Error('undefined');
  return x;
}
const txt = (x: Exact | undefined): string => toText(must(x));
function row(fields: Readonly<Record<string, SlotValue>>): SlotRow {
  return {
    key: String(fields['price']),
    get: (s) => fields[s],
    num: () => undefined,
    time: () => undefined,
  };
}
type Plot = Extract<ReturnType<typeof ladderBook>, { kind: 'plot' }>;
const plot = (b: ReturnType<typeof ladderBook>): Plot => {
  if (b.kind !== 'plot') throw new Error('unplottable');
  return b;
};
const at = (b: Plot, price: string) => {
  for (const r of b.rows.values()) {
    if (toText(r.price) === price || priceLabel(r.price, b.scale) === price) return r;
  }
  return undefined;
};

/** A one-tick book, price descending: asks 100.03/100.02, bids 100.01/100.00. */
const BOOK = (): SlotRow[] => [
  row({ symbol: 'X', price: '100.03', bidSize: 0, askSize: 30 }),
  row({ symbol: 'X', price: '100.02', bidSize: 0, askSize: 20, last: true, volume: 5 }),
  row({ symbol: 'X', price: '100.01', bidSize: 10, askSize: 0, volume: 7 }),
  row({ symbol: 'X', price: '100.00', bidSize: 40, askSize: 0 }),
];

describe('ladder model: tick and grid', () => {
  it('derives the tick as the GCD of adjacent differences', () => {
    expect(toText(deriveTick([e('100.03'), e('100.02'), e('100.00')]))).toBe('0.01');
    expect(toText(deriveTick([e('100.10'), e('100.00'), e('99.90')]))).toBe('0.10');
  });

  it('non-contiguous rows: every size stays on its own price (GCD 0.01, not the smallest gap 0.02)', () => {
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100.06', bidSize: 0, askSize: 6 }),
          row({ symbol: 'X', price: '100.03', bidSize: 0, askSize: 3 }),
          row({ symbol: 'X', price: '100.01', bidSize: 1, askSize: 0 }),
        ],
        undefined
      )
    );
    expect(toText(b.tick)).toBe('0.01');
    expect(at(b, '100.03') && cellText(must(at(b, '100.03')).ask)).toBe('3');
    expect(at(b, '100.01') && cellText(must(at(b, '100.01')).bid)).toBe('1');
    expect(at(b, '100.02')).toBeUndefined(); // nothing rests there
  });

  it('one price, or duplicates of one price: one unit at the scale', () => {
    expect(toText(deriveTick([e('100.00')]))).toBe('0.01');
    expect(toText(deriveTick([e('100.1'), e('100.10')]))).toBe('0.01');
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100.1', bidSize: 2, askSize: 0 }),
          row({ symbol: 'X', price: '100.10', bidSize: 3, askSize: 0 }),
        ],
        undefined
      )
    );
    expect(b.rows.size).toBe(1);
    expect(cellText(must([...b.rows.values()][0]).bid)).toBe('5');
  });

  it('a given tick that does not divide the prices: rows merge, sums exact, best and last merged', () => {
    const b = plot(ladderBook(BOOK(), e('0.05')));
    // 100.03, 100.02, 100.01, 100.00 all floor to 100.00.
    expect(b.rows.size).toBe(1);
    const r = must(at(b, '100.00'));
    expect(cellText(r.ask)).toBe('50');
    expect(cellText(r.bid)).toBe('50');
    expect(cellText(r.volume)).toBe('12');
    expect(r.last).toBe(true);
    expect(txt(b.bestBid)).toBe(txt(b.bestAsk));
  });

  it('floors toward minus infinity for negative prices', () => {
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '0.01', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: '-0.03', bidSize: 2, askSize: 0 }),
        ],
        e('0.05')
      )
    );
    expect(at(b, '-0.05')).toBeDefined(); // -0.03 → -0.05, not 0.00
    expect(at(b, '0.00')).toBeDefined(); // 0.01 → 0.00
  });

  it('the mid of a negative one-tick spread stays on the bid side', () => {
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '-0.01', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: '-0.02', bidSize: 2, askSize: 0 }),
        ],
        undefined
      )
    );
    expect(txt(b.focus)).toBe('-0.02');
    // Above zero, the same: the bid row.
    const up = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '0.02', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: '0.01', bidSize: 2, askSize: 0 }),
        ],
        undefined
      )
    );
    expect(txt(up.focus)).toBe('0.01');
  });

  it('unplottable: an exponent-form price, 65 characters, a missing price on a gap row', () => {
    expect(ladderBook([row({ price: 5e-7, bidSize: 1 })], undefined).kind).toBe('unplottable');
    expect(ladderBook([row({ price: `1${'0'.repeat(64)}`, bidSize: 1 })], undefined).kind).toBe(
      'unplottable'
    );
    expect(ladderBook([row({ price: `1${'0'.repeat(63)}`, bidSize: 1 })], undefined).kind).toBe(
      'plot'
    );
    expect(
      ladderBook([row({ price: '1', bidSize: 1 }), row({ bidSize: 0, askSize: 0 })], undefined).kind
    ).toBe('unplottable');
  });

  it('the tickSize option: a positive plain decimal of at most 64 characters', () => {
    expect(txt(tickOption('0.05'))).toBe('0.05');
    expect(tickOption('')).toBeUndefined();
    expect(tickOption('0')).toBeUndefined();
    expect(tickOption('-0.05')).toBeUndefined();
    expect(tickOption('1e-2')).toBeUndefined();
    expect(tickOption(0.05)).toBeUndefined();
    expect(tickOption(`0.${'0'.repeat(61)}1`)).toBeDefined(); // 64 characters
    expect(tickOption(`0.${'0'.repeat(62)}1`)).toBeUndefined(); // 65
  });
});

describe('ladder model: the running grid (design round 2)', () => {
  const rows = (prices: string[]) =>
    prices.map((price, i) =>
      row({
        symbol: 'X',
        price,
        bidSize: i === prices.length - 1 ? 1 : 0,
        askSize: i === 0 ? 1 : 0,
      })
    );

  it('the origin is the first price seen; the deepest ask moving keeps the grid', () => {
    const first = plot(ladderBook(rows(['100.05', '100.02', '100.00']), undefined));
    expect(toText(first.grid.origin)).toBe('100.05');
    expect(toText(first.tick)).toBe('0.01');
    // The deepest ask leaves and a new one appears: same origin, same tick.
    const next = plot(ladderBook(rows(['100.04', '100.02', '100.00']), undefined, first.grid));
    expect(toText(next.grid.origin)).toBe('100.05');
    expect(toText(next.tick)).toBe('0.01');
  });

  it('a levels-only book that gains then loses a finer price keeps the refined tick', () => {
    const coarse = plot(ladderBook(rows(['100.04', '100.02', '99.98', '99.96']), undefined));
    expect(toText(coarse.tick)).toBe('0.02');
    const fine = plot(
      ladderBook(rows(['100.04', '100.02', '99.99', '99.96']), undefined, coarse.grid)
    );
    expect(toText(fine.tick)).toBe('0.01');
    const back = plot(
      ladderBook(rows(['100.04', '100.02', '99.98', '99.96']), undefined, fine.grid)
    );
    expect(toText(back.tick)).toBe('0.01'); // refined for good: the column's spacing never flips back
  });

  it('a given tick ignores the running grid', () => {
    const b = plot(ladderBook(rows(['100.03', '100.00']), e('0.05')));
    expect(toText(b.tick)).toBe('0.05');
    expect(b.derived).toBe(false);
  });

  it('a float p += 0.01 feed derives a tick of float noise: unplottable, set tickSize', () => {
    let p = 100;
    const prices: number[] = [];
    for (let i = 0; i < 4; i++) {
      p += 0.01;
      prices.push(p);
    }
    const noisy = prices
      .reverse()
      .map((price, i) =>
        row({ symbol: 'X', price, bidSize: i === 3 ? 1 : 0, askSize: i === 0 ? 1 : 0 })
      );
    const b = ladderBook(noisy, undefined);
    expect(b).toMatchObject({ kind: 'unplottable', reason: 'span' });
    // The refined grid comes back, for the caller to keep until a link change.
    expect(b.kind === 'unplottable' && b.reason === 'span' && b.grid.derived).toBe(true);
    expect(ladderBook(noisy, e('0.01')).kind).toBe('plot'); // the remedy
  });
});

describe('ladder model: formatting by kind (design round 2)', () => {
  it('one contributor or several, the same kind of text', () => {
    expect(cellText({ values: [1500] })).toBe(cellText({ values: [1000, 500] }));
    expect(cellText({ values: [1500] })).toMatch(/^1.500$/);
    expect(cellText({ values: [0.1, 0.2] })).toBe('0.3'); // floats read exactly
    expect(cellText({ values: ['100.10'] })).toBe('100.10');
    expect(cellText({ values: [Number.POSITIVE_INFINITY] })).toBe('—');
    expect(cellText({ values: [1, Number.NaN] })).toBe('—');
  });
});

describe('ladder model: values, best and last', () => {
  it('best bid and ask; the last row; the focus is the last row', () => {
    const b = plot(ladderBook(BOOK(), undefined));
    expect(txt(b.bestBid)).toBe('100.01');
    expect(txt(b.bestAsk)).toBe('100.02');
    expect(txt(b.last)).toBe('100.02');
    expect(txt(b.focus)).toBe('100.02');
  });

  it('two marked rows (an event between callbacks): the higher wins; none: the focus is the mid', () => {
    const two = BOOK().map((r, i) =>
      i === 0 ? row({ symbol: 'X', price: '100.03', bidSize: 0, askSize: 30, last: true }) : r
    );
    const twoBook = plot(ladderBook(two, undefined));
    expect(txt(twoBook.last)).toBe('100.03');
    // Only the higher row is MARKED: one last row, never two.
    expect([...twoBook.rows.values()].filter((r) => r.last).map((r) => toText(r.price))).toEqual([
      '100.03',
    ]);
    const none = BOOK().map((r) =>
      row({
        symbol: 'X',
        price: must(r.get('price')),
        bidSize: must(r.get('bidSize')),
        askSize: must(r.get('askSize')),
      })
    );
    const b = plot(ladderBook(none, undefined));
    expect(b.last).toBeUndefined();
    expect(txt(b.focus)).toBe('100.01'); // the mid of 100.01/100.02, floored
  });

  it('sums only real levels; exact up to 64 characters, numeric beyond or with floats; — when infinite', () => {
    expect(cellText({ values: [] })).toBe('');
    expect(cellText({ values: ['1.10', '2.20'] })).toBe('3.30');
    expect(cellText({ values: [5, '2.5'] })).toBe('7.5');
    // A 64-character decimal string sums exactly, as plain text; a longer one is shown as sent
    // alone and `—` summed (never a locale's convention in a string column).
    expect(cellText({ values: [`1${'0'.repeat(63)}`, '1'] })).toBe(`1${'0'.repeat(62)}1`);
    expect(cellText({ values: [`1${'0'.repeat(64)}`] })).toBe(`1${'0'.repeat(64)}`);
    expect(cellText({ values: [`1${'0'.repeat(64)}`, '1'] })).toBe('—');
    expect(cellText({ values: [1.5, 2.25] })).toMatch(/^3[.,]75$/);
    expect(cellText({ values: [1.7e308, 1.7e308] })).toBe('—');
    // A negative or zero size is not a level: it never reaches a cell (1.01 and 1.00 share the 1.00 row).
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '1.01', bidSize: 4, askSize: 0 }),
          row({ symbol: 'X', price: '1.00', bidSize: -5, askSize: 3 }),
        ],
        e('0.05')
      )
    );
    expect(b.rows.size).toBe(1);
    expect(cellText(must([...b.rows.values()][0]).bid)).toBe('4');
  });

  it('price labels at the larger of the tick and price scales', () => {
    expect(priceLabel(e('7'), 2)).toBe('7.00');
    expect(priceLabel(e('100.05'), 2)).toBe('100.05');
  });
});

describe('ladder model: rows shown, band, centering, scrolling', () => {
  it('rows shown: from the height, capped by levels, at least 1, always odd', () => {
    expect(rowsShown(undefined, 25)).toBe(25);
    expect(rowsShown(undefined, 24)).toBe(23);
    expect(rowsShown(0, 25)).toBe(1); // measured, too small for a row: 1, not unmeasured
    expect(rowsShown(200, 25)).toBe(9); // 10 rows fit → odd 9
    expect(rowsShown(40, 25)).toBe(1); // 2 rows fit → odd 1: fewer rows, never clipped
    expect(rowsShown(100, 25)).toBe(5);
    expect(rowsShown(280, 25, 28)).toBe(9); // the density token's row height: 10 fit → 9
    expect(rowsShown(5000, 101)).toBe(101);
  });

  it('band: floor((n − 1) / 4)', () => {
    expect([band(5), band(7), band(25), band(101)]).toEqual([1, 1, 6, 25]);
  });

  it('shown prices: anchor ± h, highest first', () => {
    expect(shownPrices(e('100.00'), e('0.01'), 5).map(toText)).toEqual([
      '100.02',
      '100.01',
      '100.00',
      '99.99',
      '99.98',
    ]);
  });

  const book = (last: string) =>
    plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100.10', bidSize: 0, askSize: 1 }),
          row({ symbol: 'X', price: last, bidSize: 0, askSize: 0, last: true }),
          row({ symbol: 'X', price: '99.90', bidSize: 1, askSize: 0 }),
        ],
        e('0.01')
      )
    );

  it('first book centers on the focus; the anchor holds inside the band and jumps outside it', () => {
    let s = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, true); // band 1
    expect(txt(s.anchor)).toBe('100.00');
    for (const [last, anchor] of [
      ['100.01', '100.00'], // +1: inside
      ['99.99', '100.00'], // -1: inside
      ['100.02', '100.02'], // +2: outside → jump
      ['100.01', '100.02'], // -1 from the new anchor: inside
      ['99.99', '99.99'], // -3: outside
    ] as const) {
      s = recenter(s, 'X', book(last), 7, true);
      expect(txt(s.anchor), last).toBe(anchor);
    }
    // n = 25 (band 6): +6 holds, +7 jumps.
    let w = recenter(INITIAL_CENTER, 'X', book('100.00'), 25, true);
    w = recenter(w, 'X', book('100.06'), 25, true);
    expect(txt(w.anchor)).toBe('100.00');
    w = recenter(w, 'X', book('100.07'), 25, true);
    expect(txt(w.anchor)).toBe('100.07');
    w = recenter(w, 'X', book('100.01'), 25, true);
    expect(txt(w.anchor)).toBe('100.07'); // -6 holds
    w = recenter(w, 'X', book('100.00'), 25, true);
    expect(txt(w.anchor)).toBe('100.00'); // -7 jumps
  });

  it('auto-center off, or suspended by a scroll, keeps the anchor; Center resumes', () => {
    let s = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, false);
    s = recenter(s, 'X', book('100.05'), 7, false);
    expect(txt(s.anchor)).toBe('100.00');
    let a = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, true);
    a = scrolled(a, 3, e('0.01'));
    expect(txt(a.anchor)).toBe('100.03');
    expect(a.suspended).toBe(true);
    a = recenter(a, 'X', book('99.90'), 7, true);
    expect(txt(a.anchor)).toBe('100.03'); // suspended: no jump
    a = centered(a, book('99.95').focus);
    expect(txt(a.anchor)).toBe('99.95');
    expect(a.suspended).toBe(false);
  });

  it('a link change re-centers and resumes; a resync (same symbol) keeps; a grid change keeps', () => {
    let s = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, true);
    s = scrolled(s, 5, e('0.01'));
    const kept = recenter(s, 'X', book('99.90'), 7, true);
    expect(txt(kept.anchor)).toBe('100.05');
    expect(kept.suspended).toBe(true);
    const linked = recenter(s, 'Y', book('99.90'), 7, true);
    expect(txt(linked.anchor)).toBe('99.90');
    expect(linked.suspended).toBe(false);
    // A grid change for the same symbol (a refining derived tick, or another given tick) keeps the anchor.
    const regrid = recenter(
      s,
      'X',
      plot(
        ladderBook(
          [row({ symbol: 'X', price: '99.90', bidSize: 1, askSize: 0, last: true })],
          e('0.05')
        )
      ),
      7,
      true
    );
    expect(txt(regrid.anchor)).toBe('100.05');
  });

  it('wheel: a pixel stream accumulates; a line notch is a row; deltaY 0 moves nothing', () => {
    let acc = 0;
    let ticks = 0;
    for (let i = 0; i < 10; i++) {
      const r = wheelTicks(acc, 4, 0, 25); // a trackpad's 4px events
      acc = r.accumulated;
      ticks += r.ticks;
    }
    expect(ticks).toBe(-2); // 40px down = 2 rows down
    expect(acc).toBe(0);
    expect(wheelTicks(0, -1, 1, 25)).toEqual({ ticks: 1, accumulated: 0 }); // one line up
    expect(wheelTicks(0, 1, 2, 5).ticks).toBe(-5); // one page down = 5 rows
    expect(wheelTicks(7, 0, 0, 25)).toEqual({ ticks: 0, accumulated: 7 });
    expect(wheelTicks(0, 13, 0, 25)).toEqual({ ticks: 0, accumulated: 13 }); // under a row: remainder kept
  });
});

describe('ladder model: design round 3', () => {
  it('the one-unit placeholder never seeds the GCD; a scrolled anchor snaps onto the grid', () => {
    const first = plot(
      ladderBook([row({ symbol: 'X', price: '100.00', bidSize: 1, last: true })], undefined)
    );
    expect(toText(first.tick)).toBe('0.01'); // the placeholder
    expect(first.grid.gcd).toBeUndefined();
    let s = recenter(INITIAL_CENTER, 'X', first, 7, true);
    s = scrolled(s, 3, first.tick);
    expect(txt(s.anchor)).toBe('100.03');
    const spaced = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100.10', askSize: 1 }),
          row({ symbol: 'X', price: '100.05', askSize: 1 }),
          row({ symbol: 'X', price: '100.00', bidSize: 1 }),
        ],
        undefined,
        priorGrid(s, 'X')
      )
    );
    expect(toText(spaced.tick)).toBe('0.05');
    s = recenter(s, 'X', spaced, 7, true);
    expect(txt(s.anchor)).toBe('100.00'); // floor(100.03) on the 0.05 grid
    expect(s.suspended).toBe(true);
  });

  it('a link change restarts the grid: two symbols with different spacings', () => {
    const x = plot(
      ladderBook(
        [row({ price: '100.01', askSize: 1 }), row({ price: '100.00', bidSize: 1 })],
        undefined
      )
    );
    const s = recenter(INITIAL_CENTER, 'X', x, 7, true);
    expect(priorGrid(s, 'X')).toBe(x.grid);
    expect(priorGrid(s, 'Y')).toBeUndefined();
    const yRows = [
      row({ price: '50.10', askSize: 1 }),
      row({ price: '50.05', askSize: 1 }),
      row({ price: '50.00', bidSize: 1 }),
    ];
    const y = plot(ladderBook(yRows, undefined, priorGrid(s, 'Y')));
    expect(toText(y.tick)).toBe('0.05');
    // Carried over, X's grid would have kept 0.01:
    expect(toText(plot(ladderBook(yRows, undefined, s.grid)).tick)).toBe('0.01');
  });

  it('formats by the column kind: one convention per column (de-DE)', () => {
    expect(cellText({ values: [3000] }, 'de-DE')).toBe('3.000');
    expect(cellText({ values: [3.3] }, 'de-DE')).toBe('3,3');
    expect(cellText({ values: [1.1, 2.2] }, 'de-DE')).toBe('3,3'); // exact, not 3,3000000000000003
    expect(cellText({ values: [1.1, 2.2] }, 'en-US')).toBe('3.3');
    expect(cellText({ values: ['3000'] }, 'de-DE')).toBe('3000'); // decimal strings as sent
    expect(cellText({ values: ['1.10', '2.20'] }, 'de-DE')).toBe('3.30');
    // Numbers: no trailing zeros (as the order book), at most 20 fraction digits.
    expect(cellText({ values: [0.25, 0.75] }, 'de-DE')).toBe('1');
    expect(cellText({ values: [1.15, 2.15] }, 'de-DE')).toBe('3,3');
    expect(cellText({ values: [1.2345678901234567e-6, 1] }, 'en-US')).toMatch(/^1\.\d{1,20}$/);
  });

  it('Page moves max(1, n - 1); the wheel uses the token row height', () => {
    expect(pageTicks(1)).toBe(1);
    expect(pageTicks(7)).toBe(6);
    expect(wheelTicks(0, 28, 0, 25, 28)).toEqual({ ticks: -1, accumulated: 0 });
    expect(wheelTicks(0, 20, 0, 25, 28).ticks).toBe(0);
  });
});

describe('ladder model: review of !489', () => {
  it('a given tick over prices beyond 2^53 ticks lands every size and the last on its own row', () => {
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100000000.00000003', bidSize: 0, askSize: 3, last: true }),
          row({ symbol: 'X', price: '100000000.00000001', bidSize: 1, askSize: 0 }),
        ],
        e('0.00000001')
      )
    );
    expect(cellText(must(at(b, '100000000.00000003')).ask)).toBe('3');
    expect(must(at(b, '100000000.00000003')).last).toBe(true);
    expect(cellText(must(at(b, '100000000.00000001')).bid)).toBe('1');
    expect(at(b, '100000000.00000004')).toBeUndefined();
    expect(at(b, '100000000.00000000')).toBeUndefined();
  });

  it('a derived grid floors from its ORIGIN: an offset grid keeps each size on its own price', () => {
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100.13', bidSize: 0, askSize: 13 }),
          row({ symbol: 'X', price: '100.08', bidSize: 0, askSize: 8 }),
          row({ symbol: 'X', price: '100.03', bidSize: 3, askSize: 0 }),
        ],
        undefined
      )
    );
    expect(toText(b.tick)).toBe('0.05');
    expect(toText(b.origin)).toBe('100.13'); // the first price seen: off zero's 0.05 grid
    expect(cellText(must(at(b, '100.13')).ask)).toBe('13');
    expect(cellText(must(at(b, '100.08')).ask)).toBe('8');
    expect(cellText(must(at(b, '100.03')).bid)).toBe('3');
    expect(at(b, '100.10')).toBeUndefined();
  });

  it('numbers format from their EXACT string, not through a double', () => {
    expect(cellText({ values: [0.1234567890123456, 1000] }, 'en-US')).toBe(
      '1,000.1234567890123456'
    );
  });

  it('volume: zero is not summed; an infinite volume shows — as an infinite size does', () => {
    const b = plot(
      ladderBook(
        [
          row({ symbol: 'X', price: '100.01', bidSize: 0, askSize: 1, volume: 0 }),
          row({
            symbol: 'X',
            price: '100.00',
            bidSize: 1,
            askSize: 0,
            volume: Number.POSITIVE_INFINITY,
          }),
        ],
        undefined
      )
    );
    expect(cellText(must(at(b, '100.01')).volume)).toBe('');
    expect(cellText(must(at(b, '100.00')).volume)).toBe('—');
  });
});

describe('ladder model: the hover pause and disarming (#299)', () => {
  const book = (last: string, symbol = 'X') =>
    plot(
      ladderBook(
        [
          row({ symbol, price: '100.10', bidSize: 0, askSize: 1 }),
          row({ symbol, price: last, bidSize: 0, askSize: 0, last: true }),
          row({ symbol, price: '99.90', bidSize: 1, askSize: 0 }),
        ],
        e('0.01')
      )
    );

  it('paused, a focus leaving the band does not move the anchor; the same book unpaused does', () => {
    const s = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, true);
    expect(txt(recenter(s, 'X', book('100.05'), 7, true, true).anchor)).toBe('100.00');
    expect(txt(recenter(s, 'X', book('100.05'), 7, true, false).anchor)).toBe('100.05');
  });

  it('paused, a first book and a link change still anchor', () => {
    const first = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, true, true);
    expect(txt(first.anchor)).toBe('100.00');
    const linked = recenter(first, 'Y', book('100.04', 'Y'), 7, true, true);
    expect(txt(linked.anchor)).toBe('100.04');
  });

  it('paused, the user still scrolls and centers (those are the user moving the prices)', () => {
    const s = recenter(INITIAL_CENTER, 'X', book('100.00'), 7, true, true);
    const up = scrolled(s, 2, e('0.01'));
    expect(txt(recenter(up, 'X', book('100.00'), 7, true, true).anchor)).toBe('100.02');
    const back = centered(up, e('100.00'));
    expect(txt(recenter(back, 'X', book('100.00'), 7, true, true).anchor)).toBe('100.00');
  });

  const LAYOUT: Layout = {
    state: 'book',
    symbol: 'X',
    tick: e('0.01'),
    origin: e('100.00'),
    anchor: e('100.00'),
    n: 7,
    rowHeight: 28,
    width: 300,
    columns: 'bid,price,ask',
    top: 100,
    left: 20,
  };

  it('nothing changed, or only data that moves no row: armed', () => {
    expect(disarms(LAYOUT, { ...LAYOUT }, undefined)).toBe(false);
  });

  it('the first paint has nothing to compare with: armed', () => {
    expect(disarms(undefined, LAYOUT, undefined)).toBe(false);
  });

  it('a user scroll alone, or the user’s Center, does not disarm', () => {
    expect(disarms(LAYOUT, { ...LAYOUT, anchor: e('100.02') }, e('100.02'))).toBe(false);
  });

  it('the anchor moved without the user: disarmed', () => {
    expect(disarms(LAYOUT, { ...LAYOUT, anchor: e('100.02') }, undefined)).toBe(true);
    // ...or further than the user moved it.
    expect(disarms(LAYOUT, { ...LAYOUT, anchor: e('100.03') }, e('100.02'))).toBe(true);
  });

  it.each<[string, Partial<Layout>]>([
    ['a link change', { symbol: 'Y' }],
    ['a state change (a span book returning, a first book)', { state: 'unplottable' }],
    ['a derived tick refining', { tick: e('0.005') }],
    ['a new grid origin', { origin: e('100.001') }],
    ['a resize that alters n', { n: 5 }],
    ['a density change that keeps n', { rowHeight: 34 }],
    ['a width-only resize', { width: 301 }],
    ['a column set change', { columns: 'volume,bid,price,ask' }],
    ['chrome appearing above the ladder (the rows move down)', { top: 130 }],
    ['the ladder moving sideways', { left: 0 }],
  ])('%s disarms, alone and with a user scroll in the same frame', (_what, change) => {
    expect(disarms(LAYOUT, { ...LAYOUT, ...change }, undefined)).toBe(true);
    expect(disarms(LAYOUT, { ...LAYOUT, ...change, anchor: e('100.02') }, e('100.02'))).toBe(true);
  });
});
