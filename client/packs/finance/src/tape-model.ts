/**
 * The time-and-sales tape's model (#297; docs/design/features/packs/finance-time-and-sales.md, "The
 * tick"): from the rows of a window (newest first, as delivered), each trade's tick and whether it is
 * large. Pure, so every rule is testable without the DOM.
 */
import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';

import { decimalDiff } from './order-book-model.js';

export type Tick = 'up' | 'down' | 'neutral';

export interface Trade {
  readonly row: SlotRow;
  readonly tick: Tick;
  readonly large: boolean;
}

/**
 * The sign of `a − b`: −1, 0 or 1, decided EXACTLY (two decimal strings by their digits, two numbers
 * numerically), or `undefined` when the two cannot be compared (a non-plain or over-long decimal, a
 * non-finite number, a decimal against a number, or a missing value).
 */
export function compareValues(
  a: SlotValue | undefined,
  b: SlotValue | undefined
): -1 | 0 | 1 | undefined {
  if (typeof a === 'string' && typeof b === 'string') {
    const diff = decimalDiff(a, b);
    if (diff === undefined) {
      return undefined;
    }
    if (diff.startsWith('-')) {
      return -1;
    }
    return /[1-9]/.test(diff) ? 1 : 0;
  }
  if (typeof a === 'number' && typeof b === 'number' && Number.isFinite(a) && Number.isFinite(b)) {
    return a > b ? 1 : a < b ? -1 : 0;
  }
  return undefined;
}

/**
 * Whether a size is at or above the threshold (a safe integer; 0 or less, or anything else, is never).
 * A number size compares numerically; a decimal size by its digits against `BigInt(threshold)`, which
 * is exact for every safe integer and never has an exponent. A decimal over 64 characters is never
 * large (the comparator's bound).
 */
export function isLarge(size: SlotValue | undefined, threshold: number): boolean {
  if (!Number.isSafeInteger(threshold) || threshold <= 0) {
    return false;
  }
  if (typeof size === 'number') {
    return Number.isFinite(size) && size >= threshold;
  }
  if (typeof size === 'string') {
    const sign = compareValues(size, BigInt(threshold).toString());
    return sign !== undefined && sign >= 0;
  }
  return false;
}

/**
 * The trades of a window, in the window's order (newest first), each with its tick: compared with the
 * previous (older) trade of the same symbol, `up` above, `down` below, and on an equal price the last
 * direction; the first trade of a symbol, or one after a price that cannot be compared, is `neutral`.
 * A row without a string `symbol` is neutral and joins no chain.
 */
export function tapeModel(rows: readonly SlotRow[], largeSize: number): Trade[] {
  interface Chain {
    price: SlotValue | undefined;
    last: Tick;
  }
  const chains = new Map<string, Chain>();
  const ticks: Tick[] = new Array<Tick>(rows.length).fill('neutral');
  for (let i = rows.length - 1; i >= 0; i--) {
    const row = rows[i];
    if (row === undefined) {
      continue;
    }
    const symbol = row.get('symbol');
    if (typeof symbol !== 'string') {
      // No instrument: neutral, and part of no chain, so it is never compared with another instrument's
      // trade (Codex design round 2: a required slot binds a column, not a value in every row).
      continue;
    }
    const group = symbol;
    const price = row.get('price');
    const chain = chains.get(group);
    let tick: Tick = 'neutral';
    if (chain !== undefined) {
      const sign = compareValues(price, chain.price);
      if (sign === undefined) {
        tick = 'neutral'; // the chain breaks: this trade is neutral and the next starts afresh
        chains.set(group, { price, last: 'neutral' });
        ticks[i] = tick;
        continue;
      }
      tick = sign > 0 ? 'up' : sign < 0 ? 'down' : chain.last;
    }
    chains.set(group, { price, last: tick });
    ticks[i] = tick;
  }
  return rows.map((row, i) => ({
    row,
    tick: ticks[i] ?? 'neutral',
    large: isLarge(row.get('size'), largeSize),
  }));
}
