/**
 * `finance.order-book`'s model: the levels to show and the spread, from one instrument's book rows
 * (already known to be one whole book: `bookState`). Pure, so it is tested without a DOM.
 */
import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';

import { hasSize } from './book-state.js';
import { isPlainDecimal } from './decimal.js';

export type SizeBar = 'level' | 'cumulative' | 'none';

export interface Level {
  readonly row: SlotRow;
  /** The price as sent (a decimal keeps its scale). */
  readonly price: string;
  /** The size as display text: a decimal as sent, a number formatted for the locale. */
  readonly sizeText: string;
  /** The order count, when that side's order slot is bound and the value is a number. */
  readonly orders: number | undefined;
  /** The bar's length, 0..1 of the largest value shown on either side; 0 when bars are off. */
  readonly bar: number;
}

/** Which sides have their order-count slot bound: each side is independent. */
export interface OrdersBound {
  readonly bid: boolean;
  readonly ask: boolean;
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

/** The longest price string the spread is computed for. */
export const MAX_PRICE_LENGTH = 64;

/**
 * `a - b` on decimal strings, exactly: both are scaled to the larger scale as BigInts, so `100.10` and
 * `100.0` give `0.10`, never a float artefact. Undefined unless both are plain decimals.
 */
export function decimalDiff(a: string, b: string): string | undefined {
  // A price is short. The scan is linear on any input, but BigInt parsing grows faster than linear
  // (measured: ~150 ms at 400,000 digits), so a longer string is not a price and the spread is blank.
  if (a.length > MAX_PRICE_LENGTH || b.length > MAX_PRICE_LENGTH) {
    return undefined;
  }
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

// Every fraction digit a float64 carries: the default (3) would show a positive 0.0004 as "0" on a level.
const sizeFormat = new Intl.NumberFormat(undefined, { maximumFractionDigits: 20 });
// Below 1e-6 a fixed format grows long, and below 1e-20 it shows a positive size as "0": scientific.
const tinySizeFormat = new Intl.NumberFormat(undefined, {
  notation: 'scientific',
  maximumSignificantDigits: 17,
});
const TINY_SIZE = 1e-6;

function formatSize(n: number): string {
  return n !== 0 && Math.abs(n) < TINY_SIZE ? tinySizeFormat.format(n) : sizeFormat.format(n);
}

/** A size as text: a decimal string as sent (exact), a number formatted for the locale. */
export function sizeText(value: SlotValue | undefined): string {
  if (typeof value === 'string') {
    return value;
  }
  return typeof value === 'number' ? formatSize(value) : '';
}

/**
 * The levels of one book: bids are the rows whose bid size is above zero, asks those whose ask size
 * is, decided exactly (`hasSize`); a gap row (both zero) is neither. Rows arrive price-descending; at
 * most `levels` per side are kept. Bars are drawn from `Number()` of each size: approximate is fine
 * for a bar, but a size that overflows to a non-finite number turns every bar off for that paint
 * rather than draw a wrong scale.
 */
export function bookModel(
  rows: readonly SlotRow[],
  levels: number,
  sizeBar: SizeBar,
  ordersBound: OrdersBound
): BookModel {
  const bidRows = rows.filter((r) => hasSize(r, 'bidSize'));
  const askRows = rows.filter((r) => hasSize(r, 'askSize')).reverse();
  interface Draft {
    readonly level: Omit<Level, 'bar'>;
    readonly size: number;
  }
  const side = (sideRows: readonly SlotRow[], slot: 'bidSize' | 'askSize'): Draft[] =>
    sideRows.slice(0, levels).map((row) => {
      const raw = row.get(slot);
      const ordersSlot = slot === 'bidSize' ? 'bidOrders' : 'askOrders';
      const bound = slot === 'bidSize' ? ordersBound.bid : ordersBound.ask;
      return {
        level: {
          row,
          price: priceText(row.get('price')) ?? '',
          sizeText: sizeText(raw),
          orders: bound ? row.num(ordersSlot) : undefined,
        },
        size: typeof raw === 'number' ? raw : Number(raw),
      };
    });
  const bids = side(bidRows, 'bidSize');
  const asks = side(askRows, 'askSize');
  const values = (drafts: readonly Draft[]): number[] => {
    let running = 0;
    return drafts.map((d) => (sizeBar === 'cumulative' ? (running += d.size) : d.size));
  };
  const bidValues = values(bids);
  const askValues = values(asks);
  const all = [...bidValues, ...askValues];
  const max = all.every(Number.isFinite) ? Math.max(0, ...all) : 0;
  const withBars = (drafts: readonly Draft[], vals: readonly number[]): readonly Level[] =>
    drafts.map((d, i) => ({
      ...d.level,
      bar: sizeBar === 'none' || max === 0 ? 0 : (vals[i] ?? 0) / max,
    }));
  const bestBid = bids[0]?.level.price;
  const bestAsk = asks[0]?.level.price;
  return {
    bids: withBars(bids, bidValues),
    asks: withBars(asks, askValues),
    spread:
      bestBid !== undefined && bestAsk !== undefined ? decimalDiff(bestAsk, bestBid) : undefined,
  };
}
