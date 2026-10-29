/**
 * The depth ladder's model (#298; docs/design/features/packs/finance-depth-ladder.md, "The ladder
 * model"). Pure: the grid, the sums, best and last, the centering state and the wheel's
 * normalisation, all testable without the DOM. Prices are exact (`exact.ts`).
 */
import type { SlotRow, SlotValue } from '@soliscode/panel-sdk';

import { hasSize } from './book-state.js';
import { isPlainDecimal } from './decimal.js';
import {
  add,
  align,
  compare,
  exact,
  floorOnGrid,
  key,
  step,
  ticksBetween,
  type Exact,
} from './exact.js';
import { MAX_PRICE_LENGTH, sizeText } from './order-book-model.js';

export const ROW_HEIGHT = 20;

/** One summed column of a grid row: the contributing values, rendered by {@link cellText}. */
export interface GridCell {
  readonly values: readonly SlotValue[];
}

interface GridRow {
  readonly price: Exact;
  readonly bid: GridCell;
  readonly ask: GridCell;
  readonly volume: GridCell;
  readonly last: boolean;
}

export type LadderBook =
  | {
      readonly kind: 'plot';
      readonly grid: Grid;
      readonly tick: Exact;
      readonly origin: Exact;
      /** True when the tick came from the data (no valid `tickSize`). */
      readonly derived: boolean;
      /** Grid rows that hold data, by canonical price key. */
      readonly rows: ReadonlyMap<string, GridRow>;
      readonly bestBid: Exact | undefined;
      readonly bestAsk: Exact | undefined;
      readonly last: Exact | undefined;
      /** The last row, else the mid; undefined only when the book has no bid or no ask and no last. */
      readonly focus: Exact | undefined;
      /** The scale the price column is shown at: the larger of the tick's and the prices'. */
      readonly scale: number;
    }
  /** A price is not an exact decimal. */
  | { readonly kind: 'unplottable'; readonly reason: 'price' }
  /**
   * The derived tick is implausibly fine. `grid` is the refined running grid, which the caller KEEPS
   * (review of !489): the refinement lasts until a link change, so a noisy feed stays unplottable
   * rather than flicker as the noisy price leaves and re-enters the window.
   */
  | { readonly kind: 'unplottable'; readonly reason: 'span'; readonly grid: Grid };

/** The running grid of one symbol (design round 2): carried across paints, restarted on a link change. */
export interface Grid {
  readonly origin: Exact;
  /** The tick in use: the given one, the GCD, or before any difference a one-unit placeholder. */
  readonly tick: Exact;
  /**
   * The GCD ACCUMULATOR of every `p − origin` seen (design round 3): `undefined` until a non-zero
   * difference arrives. Kept apart from {@link tick} so the placeholder never seeds it.
   */
  readonly gcd: Exact | undefined;
  readonly derived: boolean;
  /** The display scale: a running maximum of the tick's and the prices' scales. */
  readonly scale: number;
}

/** A derived tick so fine that the prices span more ticks than this is float noise: unplottable. */
const MAX_SPAN_TICKS = 1_000_000;

/** A `tickSize` option: a positive plain decimal of at most 64 characters, or `undefined`. */
export function tickOption(value: unknown): Exact | undefined {
  if (typeof value !== 'string' || value.length > MAX_PRICE_LENGTH || !isPlainDecimal(value)) {
    return undefined;
  }
  const tick = exact(value);
  return tick !== undefined && tick.units > 0n ? tick : undefined;
}

function gcd(a: bigint, b: bigint): bigint {
  let x = a < 0n ? -a : a;
  let y = b < 0n ? -b : b;
  while (y !== 0n) {
    [x, y] = [y, x % y];
  }
  return x;
}

/**
 * The running grid after a book's prices (design round 2). A GIVEN tick: multiples from zero, never
 * changing. DERIVED: the origin is the first price seen (`prior` carries it), and the tick the GCD of
 * every `p − origin` seen, at their common scale, which only refines. Before a non-zero difference
 * the tick is a placeholder of one unit at the scale, never stored as the accumulator.
 */
function runningGrid(
  prices: readonly Exact[],
  givenTick: Exact | undefined,
  prior: Grid | undefined
): Grid {
  const priceScale = prices.reduce((s, p) => Math.max(s, p.scale), 0);
  if (givenTick !== undefined) {
    return {
      origin: { units: 0n, scale: 0 },
      tick: givenTick,
      gcd: undefined,
      derived: false,
      scale: Math.max(priceScale, givenTick.scale, prior?.derived === false ? prior.scale : 0),
    };
  }
  const usable = prior?.derived === true ? prior : undefined;
  const origin = usable?.origin ?? prices[0] ?? { units: 0n, scale: 0 };
  const scale = Math.max(priceScale, origin.scale, usable?.tick.scale ?? 0);
  const at = (x: Exact): bigint => x.units * 10n ** BigInt(scale - x.scale);
  let g = usable?.gcd !== undefined ? at(usable.gcd) : 0n;
  const o = at(origin);
  for (const p of prices) {
    g = gcd(g, at(p) - o);
  }
  const tick: Exact = { units: g === 0n ? 1n : g, scale };
  return {
    origin,
    tick,
    gcd: g === 0n ? undefined : tick,
    derived: true,
    scale, // already the running maximum: it includes the prior tick's scale, which is the prior grid's
  };
}

/** The tick from these prices alone (a fresh running grid). */
export function deriveTick(prices: readonly Exact[]): Exact {
  return runningGrid(prices, undefined, undefined).tick;
}

/** The grid row of `p`: `origin + floor((p − origin) / tick) × tick`, floored toward −∞. */
function gridRow(p: Exact, tick: Exact, origin: Exact): Exact {
  return floorOnGrid(p, tick, origin);
}

/**
 * The ladder of a book's rows (the draw rule has passed). Unplottable if any row's price is not an
 * exact decimal (non-plain, an exponent form, over 64 characters, or missing).
 */
export function ladderBook(
  rows: readonly SlotRow[],
  givenTick: Exact | undefined,
  prior?: Grid
): LadderBook {
  const prices: Exact[] = [];
  for (const row of rows) {
    const p = exact(row.get('price'));
    if (p === undefined) {
      return { kind: 'unplottable', reason: 'price' };
    }
    prices.push(p);
  }
  if (prices.length === 0) {
    return { kind: 'unplottable', reason: 'price' };
  }
  const running = runningGrid(prices, givenTick, prior);
  const { tick, origin, scale } = running;
  if (running.derived) {
    let lo = prices[0] ?? origin;
    let hi = lo;
    for (const p of prices) {
      lo = compare(p, lo) < 0 ? p : lo;
      hi = compare(p, hi) > 0 ? p : hi;
    }
    if (ticksBetween(hi, lo, tick) > MAX_SPAN_TICKS) {
      return { kind: 'unplottable', reason: 'span', grid: running };
    }
  }
  const grid = new Map<
    string,
    { price: Exact; bid: SlotValue[]; ask: SlotValue[]; volume: SlotValue[] }
  >();
  let lastRow: Exact | undefined;
  rows.forEach((row, i) => {
    const price = gridRow(prices[i] ?? { units: 0n, scale: 0 }, tick, origin);
    const k = key(price);
    let g = grid.get(k);
    if (g === undefined) {
      g = { price, bid: [], ask: [], volume: [] };
      grid.set(k, g);
    }
    if (hasSize(row, 'bidSize')) {
      g.bid.push(row.get('bidSize') ?? 0);
    }
    if (hasSize(row, 'askSize')) {
      g.ask.push(row.get('askSize') ?? 0);
    }
    const volume = row.get('volume');
    if (isPositiveValue(volume)) {
      g.volume.push(volume);
    }
    if (row.get('last') === true) {
      // Several marked rows can be observed between an event's callbacks: the highest wins.
      if (lastRow === undefined || compare(price, lastRow) > 0) {
        lastRow = price;
      }
    }
  });
  let bestBid: Exact | undefined;
  let bestAsk: Exact | undefined;
  const out = new Map<string, GridRow>();
  for (const [k, g] of grid) {
    if (g.bid.length > 0 && (bestBid === undefined || compare(g.price, bestBid) > 0)) {
      bestBid = g.price;
    }
    if (g.ask.length > 0 && (bestAsk === undefined || compare(g.price, bestAsk) < 0)) {
      bestAsk = g.price;
    }
    out.set(k, {
      price: g.price,
      bid: { values: g.bid },
      ask: { values: g.ask },
      volume: { values: g.volume },
      last: lastRow !== undefined && key(lastRow) === k,
    });
  }
  const mid =
    bestBid !== undefined && bestAsk !== undefined
      ? gridRow(halve(add(bestBid, bestAsk)), tick, origin)
      : undefined;
  return {
    kind: 'plot',
    grid: running,
    tick,
    origin,
    derived: running.derived,
    rows: out,
    bestBid,
    bestAsk,
    last: lastRow,
    focus: lastRow ?? mid,
    scale,
  };
}

/** `x / 2`, exactly (one more decimal place). */
function halve(x: Exact): Exact {
  return { units: x.units * 5n, scale: x.scale + 1 };
}

/** A volume worth summing: above zero, decided exactly (as `hasSize`). */
function isPositiveValue(value: SlotValue | undefined): value is SlotValue {
  if (typeof value === 'number') {
    // An infinite volume is summed, so it shows `—` as an infinite size does; NaN is not above zero.
    return value > 0;
  }
  if (typeof value === 'string') {
    return hasSize(
      { key: '', get: () => value, num: () => undefined, time: () => undefined },
      'bidSize'
    );
  }
  return false;
}

const exactFormats = new Map<string, Intl.NumberFormat>();
const MAX_FRACTION_DIGITS = 20;

/** An exact decimal through `Intl` at its own scale, from its string (no float rounding). */
function formatExact(value: Exact, locale: string | undefined): string {
  const cacheKey = `${locale ?? ''}|${String(value.scale)}`;
  let format = exactFormats.get(cacheKey);
  if (format === undefined) {
    // No trailing zeros (as the order book shows a number), and at most 20 digits, the limit of an
    // engine before NumberFormat v3 (a float in [1e-6, 1) can reach a scale of 22).
    format = new Intl.NumberFormat(locale, {
      minimumFractionDigits: 0,
      maximumFractionDigits: Math.min(value.scale, MAX_FRACTION_DIGITS),
    });
    exactFormats.set(cacheKey, format);
  }
  // Intl formats a decimal STRING exactly (ES2023 NumberFormat v3; Safari 15.4+, inside the floor).
  // The ES2022 lib types `format` as number | bigint only.
  return format.format(toPlain(value) as unknown as number);
}

/**
 * A cell's text, by the COLUMN's kind (design rounds 3-4), the same for one contributor or several:
 * empty with none; `—` if any value is not finite.
 * - DECIMAL STRINGS sum exactly and show as plain text at the sum's scale (as the order book shows
 *   them). One that `exact()` refuses (over 64 characters) is shown as sent when alone and `—` when
 *   summed, so the column never switches to a locale's convention.
 * - NUMBERS read exactly (`0.1 + 0.2` is `0.3`) format through `Intl`, so integral and fractional
 *   values share one locale convention; a number `exact()` refuses (an exponent form) and a mixed
 *   cell are a numeric sum through the order book's size format.
 */
export function cellText(cell: GridCell, locale?: string): string {
  const values = cell.values;
  if (values.length === 0) {
    return '';
  }
  if (values.some((v) => typeof v === 'number' && !Number.isFinite(v))) {
    return '—';
  }
  const exacts = values.map((v) =>
    typeof v === 'string' || typeof v === 'number' ? exact(v) : undefined
  );
  const sum = exacts.every((x): x is Exact => x !== undefined)
    ? exacts.reduce((acc, x) => add(acc, x))
    : undefined;
  if (values.every((v) => typeof v === 'string')) {
    return sum !== undefined ? toPlain(sum) : values.length === 1 ? String(values[0]) : '—';
  }
  if (sum !== undefined && values.every((v) => typeof v === 'number')) {
    return formatExact(sum, locale);
  }
  const numeric = values.reduce<number>(
    (acc, v) => acc + (typeof v === 'number' ? v : Number(v)),
    0
  );
  return Number.isFinite(numeric) ? sizeText(numeric) : '—';
}

function toPlain(value: Exact): string {
  const negative = value.units < 0n;
  const digits = (negative ? -value.units : value.units).toString().padStart(value.scale + 1, '0');
  const text =
    value.scale === 0
      ? digits
      : `${digits.slice(0, digits.length - value.scale)}.${digits.slice(-value.scale)}`;
  return negative ? `-${text}` : text;
}

/** A grid price as text at the ladder's scale. */
export function priceLabel(price: Exact, scale: number): string {
  const [units] = align(price, { units: 0n, scale });
  return toPlain({ units, scale: Math.max(price.scale, scale) });
}

/**
 * The rows shown for the rows' available height: `levels` at most, at least 1, always odd. An
 * UNMEASURED panel (`undefined`: hidden or not laid out) shows `levels` (made odd); a measured height
 * too small for one row shows 1 (review of !489: 0 px read as unmeasured, so 40 px showed 25 rows).
 */
export function rowsShown(
  height: number | undefined,
  levels: number,
  rowHeight = ROW_HEIGHT
): number {
  const fit = height !== undefined && rowHeight > 0 ? Math.floor(height / rowHeight) : levels;
  const n = Math.max(1, Math.min(levels, fit));
  return n % 2 === 0 ? n - 1 : n;
}

/** The central band's half-width in ticks for `n` rows shown. */
export function band(n: number): number {
  return Math.floor((n - 1) / 4);
}

export interface CenterState {
  readonly anchor: Exact | undefined;
  readonly symbol: string | undefined;
  /** The running grid of the current symbol, carried into the next book. */
  readonly grid: Grid | undefined;
  readonly suspended: boolean;
}

export const INITIAL_CENTER: CenterState = {
  anchor: undefined,
  symbol: undefined,
  grid: undefined,
  suspended: false,
};

/** The running grid to carry into a book of `symbol`: none on a link change, so the grid restarts. */
export function priorGrid(state: CenterState, symbol: string): Grid | undefined {
  return state.symbol === symbol ? state.grid : undefined;
}

/**
 * The anchor for a new book: centered on the first book and on a link change; otherwise kept, snapped
 * onto the grid (a no-op when on it; it repairs an anchor scrolled on a placeholder tick), and moved
 * to the focus when the focus leaves the central band. The caller passes {@link priorGrid}.
 *
 * `paused` (#299: the pointer is over the ladder) holds the anchor where it is: auto-center never moves
 * a price under the pointer. A first book and a link change still anchor (there was no ladder to aim
 * at); the panel disarms trading for those ({@link disarms}).
 */
export function recenter(
  state: CenterState,
  symbol: string,
  book: Extract<LadderBook, { kind: 'plot' }>,
  n: number,
  autoCenter: boolean,
  paused = false
): CenterState {
  const focus = book.focus;
  if (state.anchor === undefined || state.symbol !== symbol) {
    // First book, or a link change: center on the focus, restart the grid, resume auto-center.
    return { anchor: focus, symbol, grid: book.grid, suspended: false };
  }
  // A refining derived tick keeps the anchor (a price of the old grid is on the new one).
  const anchor = gridRow(state.anchor, book.tick, book.origin);
  const kept: CenterState = { ...state, anchor, grid: book.grid };
  if (
    autoCenter &&
    !paused &&
    !state.suspended &&
    focus !== undefined &&
    Math.abs(ticksBetween(focus, anchor, book.tick)) > band(n)
  ) {
    return { ...kept, anchor: focus };
  }
  return kept;
}

/** A scroll of `ticks` (positive: up, to higher prices): moves the anchor and suspends auto-center. */
export function scrolled(state: CenterState, ticks: number, tick: Exact): CenterState {
  if (state.anchor === undefined || ticks === 0) {
    return state;
  }
  return { ...state, anchor: step(state.anchor, ticks, tick), suspended: true };
}

/** PageUp / PageDown's ticks for `n` rows shown: `n − 1`, at least 1. */
export function pageTicks(n: number): number {
  return Math.max(1, n - 1);
}

/** "Center": the anchor to the focus; auto-center resumes. */
export function centered(state: CenterState, focus: Exact | undefined): CenterState {
  return { ...state, anchor: focus ?? state.anchor, suspended: false };
}

/**
 * A wheel event's whole ticks and the remainder to keep: `deltaY` in pixels (mode 0), lines (1, × the
 * row height) or pages (2, × the rows shown × the row height), accumulated; one tick per row height.
 * Up (a negative `deltaY`) is positive ticks. A `deltaY` of 0 moves nothing.
 */
export function wheelTicks(
  accumulated: number,
  deltaY: number,
  deltaMode: number,
  rows: number,
  rowHeight = ROW_HEIGHT
): { ticks: number; accumulated: number } {
  if (deltaY === 0 || !Number.isFinite(deltaY)) {
    return { ticks: 0, accumulated };
  }
  const px =
    deltaMode === 1 ? deltaY * rowHeight : deltaMode === 2 ? deltaY * rows * rowHeight : deltaY;
  const total = accumulated + px;
  const whole = Math.trunc(total / rowHeight);
  return { ticks: whole === 0 ? 0 : -whole, accumulated: total - whole * rowHeight };
}

/** The grid prices shown, top to bottom: `anchor + h` … `anchor − h` ticks. */
export function shownPrices(anchor: Exact, tick: Exact, n: number): Exact[] {
  const h = (n - 1) / 2;
  const out: Exact[] = [];
  for (let i = h; i >= -h; i--) {
    out.push(step(anchor, i, tick));
  }
  return out;
}

/**
 * What one paint LAID OUT (#299): everything that decides which price is under a still pointer. The
 * book state, the symbol, the grid, the anchor, the rows shown, the row height, the root's width and the
 * column set.
 */
export interface Layout {
  readonly state: string;
  readonly symbol: string | undefined;
  readonly tick: Exact | undefined;
  readonly origin: Exact | undefined;
  readonly anchor: Exact | undefined;
  readonly n: number;
  readonly rowHeight: number;
  readonly width: number;
  readonly columns: string;
  /**
   * Where the rows sit in the viewport (round 5): chrome appearing above the ladder (a toolbar strip, a
   * header) moves every cell under a still pointer with no other field changing.
   */
  readonly top: number;
  readonly left: number;
}

const sameExact = (a: Exact | undefined, b: Exact | undefined): boolean =>
  a === undefined || b === undefined ? a === b : key(a) === key(b);

/**
 * Whether a paint, while the pointer rests on the ladder, re-laid the rows WITHOUT the user (#299): any
 * laid-out field but the anchor differs from the previous paint's, or the anchor differs from where the
 * user's own input in this frame put it (`userAnchor`: the anchor after the last scroll or Center since
 * the previous paint; undefined when the user did nothing, so the anchor must not have moved at all).
 *
 * Paints coalesce wheel, Center, data, resize and theme changes into one frame, so a frame has no single
 * cause: this compares what was LAID OUT, so a user scroll and a link change in one frame disarm in
 * either order (the symbol differs), and a user scroll alone does not. The first paint has nothing to
 * compare with: no ladder was under the pointer.
 */
export function disarms(
  previous: Layout | undefined,
  next: Layout,
  userAnchor: Exact | undefined
): boolean {
  if (previous === undefined) {
    return false;
  }
  if (
    previous.state !== next.state ||
    previous.symbol !== next.symbol ||
    !sameExact(previous.tick, next.tick) ||
    !sameExact(previous.origin, next.origin) ||
    previous.n !== next.n ||
    previous.rowHeight !== next.rowHeight ||
    previous.width !== next.width ||
    previous.columns !== next.columns ||
    previous.top !== next.top ||
    previous.left !== next.left
  ) {
    return true;
  }
  return !sameExact(next.anchor, userAnchor ?? previous.anchor);
}

export { key, type Exact };
