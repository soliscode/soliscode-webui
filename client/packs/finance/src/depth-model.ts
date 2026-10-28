/**
 * The depth chart's model (#296; docs/design/features/packs/finance-depth-chart.md, "The model"): from
 * one instrument's book rows (price descending) and the range options, the cumulative bid and ask
 * curves, or `unplottable`. Pure, so every step is testable without ECharts.
 */
import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';

import { hasSize } from './book-state.js';
import { isPlainDecimal } from './decimal.js';

type DepthRange = 'levels' | 'percent';

/** A curve point: `[price, cumulative size]`. */
type DepthPoint = readonly [number, number];

export type DepthModel =
  | {
      readonly kind: 'plot';
      /** Ascending price, lowest shown bid first, best bid last; drawn with `step: 'start'`. */
      readonly bids: readonly DepthPoint[];
      /** Ascending price, best ask first; drawn with `step: 'end'`. */
      readonly asks: readonly DepthPoint[];
      readonly mid: number;
      readonly min: number;
      readonly max: number;
      /** The best prices as sent (exact text), for the label. */
      readonly bestBid: string;
      readonly bestAsk: string;
      /** The levels drawn per side. */
      readonly bidLevels: number;
      readonly askLevels: number;
    }
  | { readonly kind: 'unplottable' };

export interface DepthOptions {
  readonly range: DepthRange;
  readonly levels: number;
  readonly percent: number;
}

/** A price as a number: a decimal string only when plain (`Number('')` is 0, `Number('1e3')` 1000). */
function priceNumber(value: SlotValue | undefined): number {
  if (typeof value === 'number') {
    return value;
  }
  return typeof value === 'string' && isPlainDecimal(value) ? Number(value) : Number.NaN;
}

/** A size as a number. The level was decided exactly (`hasSize`); this only places the curve. */
function sizeNumber(value: SlotValue | undefined): number {
  return typeof value === 'number' ? value : typeof value === 'string' ? Number(value) : Number.NaN;
}

/** A price as it was sent, for text. */
function priceLabel(value: SlotValue | undefined): string {
  return typeof value === 'string' ? value : typeof value === 'number' ? String(value) : '';
}

interface Side {
  readonly price: number;
  readonly cumulative: number;
}

/** Cumulative sums from the best level outward, over the levels in best-first order. */
function cumulate(rows: readonly SlotRow[], slot: 'bidSize' | 'askSize'): Side[] {
  let sum = 0;
  return rows.map((row) => {
    sum += sizeNumber(row.get(slot));
    return { price: priceNumber(row.get('price')), cumulative: sum };
  });
}

/**
 * An axis edge without binary noise, rounded OUTWARD: 15 significant digits, so `100 - 0.01` is 99.99,
 * not 99.99000000000001, but never inside the raw edge (`dir` −1 for a lower edge, +1 for an upper
 * one), so the axis always encloses what the raw edges enclose (Codex design round 5: nearest rounding
 * could cut a level off or collapse min onto max). ECharts' development build asserts on some noisy
 * edges (measured: 99.99000000000001 .. 100.04 throws in its nice-tick check, 99.99 .. 100.04 does
 * not); production does not check. Where no clean value can be found, the raw edge is kept.
 */
function outward(edge: number, dir: -1 | 1): number {
  if (!Number.isFinite(edge)) {
    return edge;
  }
  const encloses = (c: number): boolean => Number.isFinite(c) && (dir < 0 ? c <= edge : c >= edge);
  const nearest = Number(edge.toPrecision(15));
  if (encloses(nearest)) {
    return nearest;
  }
  // Rounded inward: one unit of the 15th significant digit further out.
  const unit = 10 ** (Math.floor(Math.log10(Math.abs(nearest))) - 14);
  const stepped = Number((nearest + dir * unit).toPrecision(15));
  return encloses(stepped) ? stepped : edge;
}

function takeWhile<T>(items: readonly T[], keep: (item: T) => boolean): T[] {
  const end = items.findIndex((item) => !keep(item));
  return end === -1 ? [...items] : items.slice(0, end);
}

/**
 * The model of a book (the draw rule has passed: one symbol, both sides). `rows` are price
 * descending, so the bids are already best first and the asks are reversed to be.
 */
export function depthModel(rows: readonly SlotRow[], options: DepthOptions): DepthModel {
  const bidRows = rows.filter((r) => hasSize(r, 'bidSize'));
  const askRows = rows.filter((r) => hasSize(r, 'askSize')).reverse();
  const bestBidRow = bidRows[0];
  const bestAskRow = askRows[0];
  if (bestBidRow === undefined || bestAskRow === undefined) {
    return { kind: 'unplottable' }; // unreachable after the draw rule; never draws half a chart
  }
  // Every level's price must be a number, not just the shown ones: a range filter would otherwise drop
  // an unreadable price silently and draw the levels around it as if it were not there.
  if (![...bidRows, ...askRows].every((r) => Number.isFinite(priceNumber(r.get('price'))))) {
    return { kind: 'unplottable' };
  }
  const bestBid = priceNumber(bestBidRow.get('price'));
  const bestAsk = priceNumber(bestAskRow.get('price'));
  // Halved first when the sum overflows: two finite prices always have a finite mid.
  const sum = bestBid + bestAsk;
  const mid = Number.isFinite(sum) ? sum / 2 : bestBid / 2 + bestAsk / 2;
  // percent / 100 first: |mid| × percent could overflow where the half-width itself does not.
  const half = Math.abs(mid) * (options.percent / 100);
  // A zero width (a mid of 0, or one so small the product underflows) falls back to the levels range.
  const byPercent = options.range === 'percent' && half > 0;

  let bids: Side[];
  let asks: Side[];
  let min: number;
  let max: number;
  if (byPercent) {
    // Membership on the RAW edges; only the drawn axis is cleaned (outward, so it encloses them).
    const low = mid - half;
    const high = mid + half;
    min = outward(low, -1);
    max = outward(high, 1);
    // The levels are best first, so the ones in range are a prefix of each side.
    bids = takeWhile(cumulate(bidRows, 'bidSize'), (s) => s.price >= low);
    asks = takeWhile(cumulate(askRows, 'askSize'), (s) => s.price <= high);
  } else {
    bids = cumulate(bidRows.slice(0, options.levels), 'bidSize');
    asks = cumulate(askRows.slice(0, options.levels), 'askSize');
    // A margin of one spread beyond the outermost shown levels, so every side has a width to draw
    // (one level a side would otherwise be a single point, which ECharts draws as nothing: Codex
    // re-review, !485).
    const spread = bestAsk - bestBid;
    min = outward((bids.at(-1)?.price ?? bestBid) - spread, -1);
    max = outward((asks.at(-1)?.price ?? bestAsk) + spread, 1);
  }

  // The span too: two finite edges can be a non-finite distance apart (a levels range over bid -4e307
  // and ask 4e307 has edges ±1.2e308 and an infinite span), which ECharts cannot normalise into an
  // axis (Codex review, !485). A percent range cannot: h ≤ |mid|, so finite edges are a finite span.
  const numbers = [mid, min, max, max - min, ...[...bids, ...asks].map((s) => s.cumulative)];
  if (!numbers.every(Number.isFinite)) {
    return { kind: 'unplottable' };
  }
  // A valid axis: the best bid below the best ask (a locked or crossed book has no spread to draw the
  // sides apart at, and a one-level crossed book would reverse the axis), and a positive width.
  // `min < max` is DEFENSIVE and no test reaches it: given bid < ask the RAW edges satisfy low < high
  // (levels: lowest bid − spread ≤ best bid < best ask ≤ highest ask + spread; percent: h ≥ 1e-4 × |mid|
  // > 0), and the drawn edges are rounded outward from them (min ≤ low, high ≤ max). It stays as the
  // stated invariant ECharts depends on; the enclosure tests check min < max on noisy books.
  if (!(bestBid < bestAsk) || !(min < max)) {
    return { kind: 'unplottable' };
  }

  const bidPoints: DepthPoint[] = bids.map((s) => [s.price, s.cumulative] as const).reverse();
  const askPoints: DepthPoint[] = asks.map((s) => [s.price, s.cumulative] as const);
  const lastBid = bids.at(-1);
  const lastAsk = asks.at(-1);
  // Flat to the axis edge, in either range: the side's size holds beyond its outermost level shown.
  // A level exactly on a percent edge needs none (and is drawn as a marked point, depth-chart-option).
  if (lastBid !== undefined && lastBid.price > min) {
    bidPoints.unshift([min, lastBid.cumulative]);
  }
  if (lastAsk !== undefined && lastAsk.price < max) {
    askPoints.push([max, lastAsk.cumulative]);
  }
  return {
    kind: 'plot',
    bids: bidPoints,
    asks: askPoints,
    mid,
    min,
    max,
    bestBid: priceLabel(bestBidRow.get('price')),
    bestAsk: priceLabel(bestAskRow.get('price')),
    bidLevels: bids.length,
    askLevels: asks.length,
  };
}
