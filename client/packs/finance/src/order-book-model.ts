/**
 * `finance.orderBook`'s model: the levels to show and the spread, from one instrument's book rows
 * (already known to be one whole book: `bookState`). Pure, so it is tested without a DOM.
 */
import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';

import { sizeOf } from './book-state.js';

export type SizeBar = 'level' | 'cumulative' | 'none';

export interface Level {
  readonly row: SlotRow;
  /** The price as sent (a decimal keeps its scale). */
  readonly price: string;
  readonly size: number;
  readonly orders: number | undefined;
  /** The bar's length, 0..1 of the largest value shown on either side; 0 when bars are off. */
  readonly bar: number;
}

export interface BookModel {
  /** Best (highest) first. */
  readonly bids: readonly Level[];
  /** Best (lowest) first. */
  readonly asks: readonly Level[];
  /** Best ask minus best bid, exact on decimal strings; undefined unless both prices parse. */
  readonly spread: string | undefined;
}

/** A price slot's value as display text: a decimal string as sent, a number by its shortest form. */
export function priceText(value: SlotValue | undefined): string | undefined {
  if (typeof value === 'string') {
    return value;
  }
  if (typeof value === 'number' && Number.isFinite(value)) {
    return String(value);
  }
  return undefined;
}

/** A plain decimal: optional '-', digits, optionally '.' and digits. One pass, no regex (feed input). */
function isPlainDecimal(s: string): boolean {
  let i = s.startsWith('-') ? 1 : 0;
  let intDigits = 0;
  while (i < s.length && s.charCodeAt(i) >= 48 && s.charCodeAt(i) <= 57) {
    i++;
    intDigits++;
  }
  if (intDigits === 0) {
    return false;
  }
  if (i === s.length) {
    return true;
  }
  if (s[i] !== '.') {
    return false;
  }
  i++;
  const fractionStart = i;
  while (i < s.length && s.charCodeAt(i) >= 48 && s.charCodeAt(i) <= 57) {
    i++;
  }
  return i === s.length && i > fractionStart;
}

/**
 * `a - b` on decimal strings, exactly: both are scaled to the larger scale as BigInts, so `100.10` and
 * `100.0` give `0.10`, never a float artefact. Undefined unless both are plain decimals.
 */
export function decimalDiff(a: string, b: string): string | undefined {
  if (!isPlainDecimal(a) || !isPlainDecimal(b)) {
    return undefined;
  }
  const scaleOf = (s: string): number => {
    const dot = s.indexOf('.');
    return dot < 0 ? 0 : s.length - dot - 1;
  };
  const scale = Math.max(scaleOf(a), scaleOf(b));
  const scaled = (s: string): bigint => {
    const [whole = '0', fraction = ''] = s.split('.');
    const negative = whole.startsWith('-');
    const digits = (negative ? whole.slice(1) : whole) + fraction.padEnd(scale, '0');
    const v = BigInt(digits);
    return negative ? -v : v;
  };
  const diff = scaled(a) - scaled(b);
  const negative = diff < 0n;
  const digits = (negative ? -diff : diff).toString().padStart(scale + 1, '0');
  const text =
    scale === 0 ? digits : `${digits.slice(0, digits.length - scale)}.${digits.slice(-scale)}`;
  return negative ? `-${text}` : text;
}

/**
 * The levels of one book: bids are the rows with `bidSize > 0`, asks those with `askSize > 0`, a gap
 * row (both zero) is neither. Rows arrive price-descending; at most `levels` per side are kept.
 */
export function bookModel(
  rows: readonly SlotRow[],
  levels: number,
  sizeBar: SizeBar,
  ordersBound: boolean
): BookModel {
  const bidRows = rows.filter((r) => sizeOf(r, 'bidSize') > 0);
  const askRows = rows.filter((r) => sizeOf(r, 'askSize') > 0).reverse();
  const side = (sideRows: readonly SlotRow[], slot: 'bidSize' | 'askSize'): Omit<Level, 'bar'>[] =>
    sideRows.slice(0, levels).map((row) => ({
      row,
      price: priceText(row.get('price')) ?? '',
      size: sizeOf(row, slot),
      orders: ordersBound ? row.num(slot === 'bidSize' ? 'bidOrders' : 'askOrders') : undefined,
    }));
  const bids = side(bidRows, 'bidSize');
  const asks = side(askRows, 'askSize');
  const values = (levelsOf: readonly Omit<Level, 'bar'>[]): number[] => {
    let running = 0;
    return levelsOf.map((l) => (sizeBar === 'cumulative' ? (running += l.size) : l.size));
  };
  const bidValues = values(bids);
  const askValues = values(asks);
  const max = Math.max(0, ...bidValues, ...askValues);
  const withBars = (
    levelsOf: readonly Omit<Level, 'bar'>[],
    vals: readonly number[]
  ): readonly Level[] =>
    levelsOf.map((l, i) => ({
      ...l,
      bar: sizeBar === 'none' || max === 0 ? 0 : (vals[i] ?? 0) / max,
    }));
  const bestBid = bids[0]?.price;
  const bestAsk = asks[0]?.price;
  return {
    bids: withBars(bids, bidValues),
    asks: withBars(asks, askValues),
    spread:
      bestBid !== undefined && bestAsk !== undefined ? decimalDiff(bestAsk, bestBid) : undefined,
  };
}
