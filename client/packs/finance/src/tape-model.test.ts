import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { compareValues, isLarge, tapeModel } from './tape-model.js';

let n = 0;
function row(fields: Readonly<Record<string, SlotValue>>): SlotRow {
  n += 1;
  return {
    key: `k${String(n)}`,
    get: (slot) => fields[slot],
    num: () => undefined,
    time: () => undefined,
  };
}

/** Rows are newest first, as the window delivers them; `prices` are given OLDEST first for reading. */
function tape(prices: SlotValue[], symbol = 'X'): SlotRow[] {
  return prices.map((price) => row({ price, size: 1, symbol })).reverse();
}
const ticks = (rows: SlotRow[]): string[] =>
  tapeModel(rows, 0)
    .map((t) => t.tick)
    .reverse();

describe('tapeModel: the tick', () => {
  it('up above the previous trade, down below; the first trade is neutral', () => {
    expect(ticks(tape(['100.00', '100.01', '100.00']))).toEqual(['neutral', 'up', 'down']);
  });

  it('an equal price keeps the last direction (zero-plus / zero-minus tick) (#297 acceptance)', () => {
    expect(ticks(tape(['100.00', '100.01', '100.01', '100.01', '99.99', '99.99']))).toEqual([
      'neutral',
      'up',
      'up',
      'up',
      'down',
      'down',
    ]);
  });

  it('equal prices before any move stay neutral', () => {
    expect(ticks(tape(['5', '5', '5']))).toEqual(['neutral', 'neutral', 'neutral']);
  });

  it('decimals compare by value, not text: 100.10 equals 100.1', () => {
    expect(ticks(tape(['100.0', '100.10', '100.1']))).toEqual(['neutral', 'up', 'up']);
  });

  it('decimals compare exactly beyond a double (no rounding to equal)', () => {
    expect(ticks(tape(['0.30000000000000000001', '0.30000000000000000002']))).toEqual([
      'neutral',
      'up',
    ]);
  });

  it('float64 prices compare numerically', () => {
    expect(ticks(tape([10.5, 10.25, 10.25]))).toEqual(['neutral', 'down', 'down']);
  });

  it('per symbol on a mixed tape: each symbol ticks against its own previous trade', () => {
    // Oldest first: A 100, B 50, A 101, B 49, A 101.
    const rows = [
      row({ symbol: 'A', price: '100' }),
      row({ symbol: 'B', price: '50' }),
      row({ symbol: 'A', price: '101' }),
      row({ symbol: 'B', price: '49' }),
      row({ symbol: 'A', price: '101' }),
    ].reverse();
    expect(ticks(rows)).toEqual(['neutral', 'neutral', 'up', 'down', 'up']);
  });

  it('a row with no symbol is neutral and joins no chain (never compared across instruments)', () => {
    // Oldest first: A 100, (no symbol) 200, A 101, (no symbol) 50.
    const rows = [
      row({ symbol: 'A', price: '100' }),
      row({ price: '200' }),
      row({ symbol: 'A', price: '101' }),
      row({ price: '50' }),
    ].reverse();
    expect(ticks(rows)).toEqual(['neutral', 'neutral', 'up', 'neutral']);
  });

  it('a price that cannot be compared breaks the chain: it and the next trade are neutral', () => {
    expect(ticks(tape(['1', '2', '1e3', '3', '4']))).toEqual([
      'neutral',
      'up',
      'neutral',
      'neutral',
      'up',
    ]);
    expect(ticks(tape(['1', 2, '3']))).toEqual(['neutral', 'neutral', 'neutral']); // decimal vs number
    // A 65-character price breaks the chain; a 64-character one is compared.
    expect(ticks(tape(['1', `2${'0'.repeat(63)}`, '3']))).toEqual(['neutral', 'up', 'down']);
    expect(ticks(tape(['1', `2${'0'.repeat(64)}`, '3', '4']))).toEqual([
      'neutral',
      'neutral',
      'neutral',
      'up',
    ]);
  });

  it('after a break the chain starts afresh, last direction included: an equal price is neutral', () => {
    expect(ticks(tape(['1', '2', 'x', '3', '3']))).toEqual([
      'neutral',
      'up',
      'neutral',
      'neutral',
      'neutral',
    ]);
  });

  it('keeps the window order (newest first) and the rows themselves', () => {
    const rows = tape(['1', '2']);
    expect(tapeModel(rows, 0).map((t) => t.row)).toEqual(rows);
  });
});

describe('compareValues and isLarge', () => {
  it('compareValues: exact for decimals, numeric for numbers, undefined across kinds', () => {
    expect(compareValues('1.0', '1')).toBe(0);
    expect(compareValues('-1', '1')).toBe(-1);
    expect(compareValues(3, 2)).toBe(1);
    expect(compareValues('1', 1)).toBeUndefined();
    expect(compareValues(Number.NaN, 1)).toBeUndefined();
    expect(compareValues(undefined, '1')).toBeUndefined();
    expect(compareValues('9'.repeat(64), '1')).toBe(1); // at the price length cap: compared
    expect(compareValues('9'.repeat(65), '1')).toBeUndefined(); // over it: refused unparsed
  });

  it('isLarge: at or above the threshold, exact for decimal sizes; 0 turns it off', () => {
    expect(isLarge(100, 100)).toBe(true);
    expect(isLarge(99, 100)).toBe(false);
    expect(isLarge('100.00', 100)).toBe(true);
    expect(isLarge('99.999999999999999999', 100)).toBe(false);
    expect(isLarge('0.5', 0.5)).toBe(false); // not an integer threshold: off
    expect(isLarge('9007199254740991', 2 ** 53 - 1)).toBe(true);
    expect(isLarge('9007199254740990.9', 2 ** 53 - 1)).toBe(false);
    expect(isLarge(`1${'0'.repeat(63)}`, 1)).toBe(true); // 64 characters: compared
    expect(isLarge(`1${'0'.repeat(64)}`, 1)).toBe(false); // 65: past the comparator's bound
    expect(isLarge(1_000_000, 0)).toBe(false);
    expect(isLarge(5, Number.NaN)).toBe(false);
    expect(isLarge(undefined, 1)).toBe(false);
    expect(isLarge('1e3', 1)).toBe(false);
  });

  it('tapeModel marks large trades', () => {
    const rows = [
      row({ price: '1', size: 500, symbol: 'X' }),
      row({ price: '1', size: 10, symbol: 'X' }),
    ];
    expect(tapeModel(rows, 100).map((t) => t.large)).toEqual([true, false]);
  });
});
