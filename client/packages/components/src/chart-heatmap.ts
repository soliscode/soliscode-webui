/**
 * The heatmap's matrix (features/charts/heatmap.md T31, #126). Pure, so it unit-tests without ECharts:
 * the feed hands it the window's rows in window order and paints what it returns.
 */
import { finiteOf } from './chart-histogram.js';

/** The binding fields the matrix reads. */
export interface MatrixSpec {
  x: string;
  y: string;
  value: string;
  /** A fixed colour scale, present together with {@link max}; otherwise the data's own extent. */
  min?: number;
  max?: number;
  /**
   * The category column's type, where it changes how a category orders and merges (from the SUBSCRIBED
   * schema): a `timestamp` (epoch micros) orders by time and is labelled as one; a `decimal` (a numeric
   * string) orders numerically and merges by exact value. Anything else keeps its string identity.
   */
  xKind?: CategoryKind;
  yKind?: CategoryKind;
}

/** One drawn cell: category indices, the colour value (clamped into a fixed scale), the raw value. */
interface HeatmapCell {
  /** "<x label> · <y label>: <raw value>", the tooltip line (the `{b}` template HTML-encodes it). */
  name: string;
  value: [number, number, number, number];
}

/** One paint's worth of matrix. */
export interface HeatmapMatrix {
  xLabels: string[];
  yLabels: string[];
  cells: HeatmapCell[];
  /** Rows not drawn: no x or y, no finite value, or a cell an earlier row already took. */
  notDrawn: number;
  /** The colour scale: the fixed range, or the drawn values' extent (`[v − 0.5, v + 0.5]` when flat). */
  lo: number;
  hi: number;
  /** The colour key's end labels, `[high, low]` (ECharts' `visualMap.text` order), unhalved. */
  scaleLabels: [string, string];
}

/**
 * A category column type that changes ordering or identity (heatmap.md T31). `int64` matters because
 * the worker decodes it (and a timestamp) through `Number()`: beyond 2^53 two distinct values arrive
 * as one double, so such a category cannot be told apart and is not drawn.
 */
type CategoryKind = 'timestamp' | 'decimal' | 'int64';

/**
 * A category's value. A finite number (and a `decimal` axis's numeric string) orders numerically;
 * anything else is text. `id` is the exact identity: two rows with the same id share a column.
 */
type Category =
  | {
      kind: 'number';
      n: number;
      id: string;
      text: string;
      time: boolean;
      /** A decimal's canonical form: it orders by this exactly, never by `n` (±1e400 is no double). */
      exact?: string;
    }
  | { kind: 'text'; label: string; raw: string };

/** The parts of `[+-]digits[.digits][(e|E)[+-]digits]`, by hand: one linear pass, no regex to audit. */
function splitDecimal(
  text: string
): { negative: boolean; int: string; frac: string; exp: string } | undefined {
  let i = 0;
  const digitsFrom = (start: number): number => {
    let end = start;
    while (end < text.length && text[end] !== undefined && '0123456789'.includes(text[end] ?? '')) {
      end += 1;
    }
    return end;
  };
  const negative = text[i] === '-';
  if (text[i] === '-' || text[i] === '+') {
    i += 1;
  }
  const intEnd = digitsFrom(i);
  const int = text.slice(i, intEnd);
  i = intEnd;
  let frac = '';
  if (text[i] === '.') {
    const fracEnd = digitsFrom(i + 1);
    frac = text.slice(i + 1, fracEnd);
    i = fracEnd;
  }
  let exp = '0';
  if (text[i] === 'e' || text[i] === 'E') {
    let start = i + 1;
    const expNegative = text[start] === '-';
    if (text[start] === '-' || text[start] === '+') {
      start += 1;
    }
    const expEnd = digitsFrom(start);
    if (expEnd === start) {
      return undefined;
    }
    exp = (expNegative ? '-' : '') + text.slice(start, expEnd);
    i = expEnd;
  }
  return i === text.length ? { negative, int, frac, exp } : undefined;
}

/**
 * A decimal string's exact canonical form, so `1.0`, `1.00` and `1e0` are one value while
 * `0.1` and `0.10000000000000000001` (equal as doubles) stay two; undefined when it is not a decimal.
 */
export function canonicalDecimal(raw: string): string | undefined {
  const parts = splitDecimal(raw.trim());
  if (parts === undefined) {
    return undefined;
  }
  const { negative, int, frac, exp } = parts;
  if (int === '' && frac === '') {
    return undefined;
  }
  // Index loops, not regexes: an unanchored `/0+$/` retries from every zero of an inner run and is
  // quadratic on a long decimal like 1000…0001, which a data source can send (review, measured).
  const all = int + frac;
  let start = 0;
  while (start < all.length && all[start] === '0') {
    start += 1;
  }
  let end = all.length;
  while (end > start && all[end - 1] === '0') {
    end -= 1;
  }
  if (start === end) {
    return '0'; // every zero, -0 included
  }
  const digits = all.slice(start, end);
  const exponent = Number(exp) - frac.length + (all.length - end);
  return `${negative ? '-' : ''}${digits}e${String(exponent)}`;
}

const collators = new Map<string, Intl.Collator>();

function collatorFor(locale?: string): Intl.Collator {
  const key = locale ?? '';
  let collator = collators.get(key);
  if (collator === undefined) {
    collator = new Intl.Collator(locale, { numeric: true });
    collators.set(key, collator);
  }
  return collator;
}

/**
 * Compare two {@link canonicalDecimal} forms exactly, over the whole decimal range (a double would
 * read 1e400 as Infinity and equate decimals that differ beyond its precision).
 */
export function compareCanonical(a: string, b: string): number {
  const parse = (c: string): { sign: number; digits: string; magnitude: number } => {
    if (c === '0') {
      return { sign: 0, digits: '', magnitude: 0 };
    }
    const negative = c.startsWith('-');
    const [digits = '', exp = '0'] = (negative ? c.slice(1) : c).split('e');
    // The position of the most significant digit: digits × 10^exp has digits.length + exp of them.
    return { sign: negative ? -1 : 1, digits, magnitude: digits.length + Number(exp) };
  };
  const x = parse(a);
  const y = parse(b);
  if (x.sign !== y.sign) {
    return x.sign - y.sign;
  }
  if (x.sign === 0) {
    return 0;
  }
  let order = x.magnitude - y.magnitude;
  if (order === 0) {
    const width = Math.max(x.digits.length, y.digits.length);
    const dx = x.digits.padEnd(width, '0');
    const dy = y.digits.padEnd(width, '0');
    order = dx < dy ? -1 : dx > dy ? 1 : 0;
  }
  return x.sign * Math.sign(order);
}

/**
 * A category from a decoded field, or undefined when the row has no coordinate there: absent, null,
 * a non-finite number (a NaN has no place in an order, and an infinity is no category), or bytes.
 * Only a `decimal` axis reads a string as a number: on a `string` column `"007"` and `"7"`, or two
 * digit-only ids beyond 2^53, are distinct values and must stay distinct categories.
 */
function categoryOf(raw: unknown, kind: CategoryKind | undefined): Category | undefined {
  if (raw === undefined || raw === null || raw instanceof Uint8Array) {
    return undefined; // publish refuses a bytes category; a lenient client draws nothing for one
  }
  if (typeof raw === 'number') {
    const integral = kind === 'timestamp' || kind === 'int64';
    if (!Number.isFinite(raw) || (integral && !Number.isSafeInteger(raw))) {
      return undefined;
    }
    // On a decimal axis even a plain number takes the exact form, so the comparator never mixes orders.
    const exact = kind === 'decimal' ? canonicalDecimal(String(raw)) : undefined;
    return {
      kind: 'number',
      n: raw,
      id: exact ?? String(raw),
      text: String(raw),
      time: kind === 'timestamp',
      ...(exact !== undefined ? { exact } : {}),
    };
  }
  // A decoded field is a string, number, bool or bytes; anything else is no category.
  if (typeof raw !== 'string' && typeof raw !== 'boolean') {
    return undefined;
  }
  const label = String(raw);
  if (kind === 'decimal' && typeof raw === 'string') {
    // Exact over the WHOLE decimal range: a BigDecimal is not bounded by a double, so neither identity
    // nor order may go through `Number` (which reads 1e400 as Infinity and 1e-400 as 0).
    const id = canonicalDecimal(raw);
    if (id !== undefined) {
      return { kind: 'number', n: Number(raw), id, text: label, time: false, exact: id };
    }
  }
  return { kind: 'text', label: label === '' ? '(blank)' : label, raw: label };
}

/** The identity of a category: two rows with the same value share a column. */
function identity(category: Category): string {
  // The raw text, not the display label: an empty string and a literal "(blank)" are two values.
  return category.kind === 'number' ? `n:${category.id}` : `t:${category.raw}`;
}

/**
 * Ascending: numbers numerically, before text; text with a numeric collator (`cpu2` < `cpu10`). Two
 * decimals compare exactly by {@link compareCanonical}, whatever their doubles read.
 */
function compare(collator: Intl.Collator): (a: Category, b: Category) => number {
  return (a, b) => {
    if (a.kind === 'number' && b.kind === 'number') {
      if (a.exact !== undefined && b.exact !== undefined) {
        return compareCanonical(a.exact, b.exact);
      }
      return a.n - b.n;
    }
    if (a.kind === 'number') {
      return -1;
    }
    if (b.kind === 'number') {
      return 1;
    }
    return collator.compare(a.label, b.label);
  };
}

/**
 * The label formatter for an axis's timestamp categories: a time of day while they fall on one local
 * day, the date as well once they span more than one (daily columns would otherwise all read 00:00:00).
 */
function timeLabels(micros: readonly number[], locale?: string): (n: number) => string {
  const day = new Intl.DateTimeFormat(locale, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
  });
  const days = new Set(micros.map((n) => day.format(n / 1000)));
  const format = new Intl.DateTimeFormat(locale, {
    ...(days.size > 1 ? { year: 'numeric', month: '2-digit', day: '2-digit' } : {}),
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });
  return (n) => format.format(n / 1000);
}

/** Index the distinct categories, ordered ascending; returns the labels and identity → index. */
function axis(
  categories: Map<string, Category>,
  collator: Intl.Collator,
  locale?: string
): { labels: string[]; index: Map<string, number> } {
  const sorted = [...categories.entries()].sort((a, b) => compare(collator)(a[1], b[1]));
  const times = sorted.flatMap(([, c]) => (c.kind === 'number' && c.time ? [c.n] : []));
  const timeLabel = times.length > 0 ? timeLabels(times, locale) : undefined;
  return {
    labels: sorted.map(([, c]) =>
      c.kind === 'text' ? c.label : c.time && timeLabel !== undefined ? timeLabel(c.n) : c.text
    ),
    index: new Map(sorted.map(([id], i) => [id, i])),
  };
}

/**
 * Build the matrix from `rows` in window order (T31). Only a DRAWABLE row claims its (x, y) pair: the
 * first one wins it, and a row with no coordinate or no finite value claims nothing.
 */
export function buildHeatmapMatrix(
  rows: readonly { fields: Record<string, unknown> }[],
  spec: MatrixSpec,
  locale?: string
): HeatmapMatrix {
  const xs = new Map<string, Category>();
  const ys = new Map<string, Category>();
  const taken = new Set<string>();
  const kept: { x: string; y: string; value: number }[] = [];
  let notDrawn = 0;
  for (const row of rows) {
    const x = categoryOf(row.fields[spec.x], spec.xKind);
    const y = categoryOf(row.fields[spec.y], spec.yKind);
    const value = finiteOf(row.fields[spec.value]);
    if (x === undefined || y === undefined || value === undefined) {
      notDrawn += 1;
      continue;
    }
    const xId = identity(x);
    const yId = identity(y);
    // JSON, not a separator: no category label can forge another pair's key.
    const pair = JSON.stringify([xId, yId]);
    if (taken.has(pair)) {
      notDrawn += 1;
      continue;
    }
    taken.add(pair);
    // The first spelling seen labels a merged numeric category ("1.0" before "1.00").
    if (!xs.has(xId)) {
      xs.set(xId, x);
    }
    if (!ys.has(yId)) {
      ys.set(yId, y);
    }
    kept.push({ x: xId, y: yId, value });
  }
  const collator = collatorFor(locale);
  const xAxis = axis(xs, collator, locale);
  const yAxis = axis(ys, collator, locale);
  const fixed = spec.min !== undefined && spec.max !== undefined;
  let lo = spec.min ?? 0;
  let hi = spec.max ?? 1;
  if (!fixed && kept.length > 0) {
    lo = Math.min(...kept.map((cell) => cell.value));
    hi = Math.max(...kept.map((cell) => cell.value));
    if (lo === hi) {
      // One honest colour rather than a zero-width scale. ±0.5 vanishes into rounding beyond 2^52, so
      // the pad grows with the value.
      const pad = Math.max(0.5, Math.abs(lo) * Number.EPSILON * 4);
      // At ±Number.MAX_VALUE one side would overflow: pad the other side twice instead.
      const up = hi + pad;
      const down = lo - pad;
      if (Number.isFinite(up) && Number.isFinite(down)) {
        lo = down;
        hi = up;
      } else if (Number.isFinite(up)) {
        hi = hi + 2 * pad;
      } else {
        lo = lo - 2 * pad;
      }
    }
  }
  // An extent too wide to subtract (values near ±1.8e308) would map every cell to the low colour:
  // halve the scale and the colour values together, which keeps their order and makes the width finite.
  const halve = !Number.isFinite(hi - lo);
  const shrink = (v: number): number => (halve ? v / 2 : v);
  const cells = kept.map((cell): HeatmapCell => {
    const xi = xAxis.index.get(cell.x) ?? 0;
    const yi = yAxis.index.get(cell.y) ?? 0;
    // Outside a fixed scale the cell is still drawn, at the edge colour; the raw value stays readable.
    const colour = fixed ? Math.min(hi, Math.max(lo, cell.value)) : cell.value;
    return {
      // The whole tooltip line: the option's `{b}` template, which ECharts HTML-encodes. The value is
      // the `finiteOf` number, so nothing un-encoded from data reaches the tooltip.
      // `$` is doubled because ECharts substitutes the name with `String.replace`, where `$&` and the
      // like are patterns; the template's replacement turns `$$` back into one `$`.
      name: `${xAxis.labels[xi] ?? ''} · ${yAxis.labels[yi] ?? ''}: ${String(cell.value)}`.replace(
        /\$/g,
        '$$$$'
      ),
      value: [xi, yi, shrink(colour), cell.value],
    };
  });
  // The colour key's end labels read the scale as the data has it, before any halving.
  const scaleLabels: [string, string] = [String(hi), String(lo)];
  lo = shrink(lo);
  hi = shrink(hi);
  return { xLabels: xAxis.labels, yLabels: yAxis.labels, cells, notDrawn, lo, hi, scaleLabels };
}
