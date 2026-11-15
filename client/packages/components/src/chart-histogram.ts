/**
 * The histogram's binning (features/charts/histogram.md T29, #280). Pure, so it unit-tests without
 * ECharts: the feed hands it the window's raw values and paints what it returns.
 */

/** The binding fields the binning reads. */
export interface BinSpec {
  bins: number;
  /** A fixed range, present together with {@link max}; otherwise the data's own extent. */
  min?: number;
  max?: number;
}

/** One paint's worth of bins. */
export interface HistogramBins {
  /** Each bin's lower edge, formatted so adjacent edges never read alike (the axis labels). */
  labels: string[];
  /** Each bin's interval for the tooltip: half-open, the last one closed. */
  intervals: string[];
  counts: number[];
  /** Values not counted: absent, null or non-finite, outside a fixed range, or an unbinnable extent. */
  notCounted: number;
}

/**
 * A data name for a `{b}` template (the pie's tooltip and label, the histogram's and heatmap's
 * tooltip, #344). ECharts substitutes the name with `String.replace`, where `$&`, `` $` `` and `$'`
 * are patterns; doubling every `$` makes the replacement put each one back as a single `$`.
 */
export function tplName(name: string): string {
  return name.replace(/\$/g, '$$$$');
}

/** A finite number from a decoded field (a decimal arrives as a numeric string), else undefined. */
export function finiteOf(raw: unknown): number | undefined {
  if (typeof raw === 'number') {
    return Number.isFinite(raw) ? raw : undefined;
  }
  if (typeof raw === 'string' && raw.trim() !== '') {
    const n = Number(raw);
    return Number.isFinite(n) ? n : undefined;
  }
  return undefined;
}

/**
 * Format the bin edges with the fewest significant digits that keep every adjacent pair distinct
 * (compact notation at a fixed precision would label 1200 and 1240 both "1.2K").
 */
function edgeFormatter(edges: readonly number[], locale?: string): (value: number) => string {
  for (let digits = 2; digits <= 21; digits += 1) {
    const format = new Intl.NumberFormat(locale, {
      notation: 'compact',
      maximumSignificantDigits: digits,
    });
    const labels = edges.map((edge) => format.format(edge));
    if (labels.every((label, i) => i === 0 || label !== labels[i - 1])) {
      return (value) => format.format(value);
    }
  }
  const exact = new Intl.NumberFormat(locale, { maximumFractionDigits: 20 });
  return (value) => exact.format(value);
}

const EMPTY: Omit<HistogramBins, 'notCounted'> = { labels: [], intervals: [], counts: [] };

/** Count `values` into `spec.bins` equal-width bins (T29). */
export function binHistogram(
  values: readonly unknown[],
  spec: BinSpec,
  locale?: string
): HistogramBins {
  const finite: number[] = [];
  let notCounted = 0;
  for (const raw of values) {
    const value = finiteOf(raw);
    if (value === undefined) {
      notCounted += 1;
    } else {
      finite.push(value);
    }
  }
  let lo: number;
  let hi: number;
  if (spec.min !== undefined && spec.max !== undefined) {
    lo = spec.min;
    hi = spec.max;
  } else if (finite.length === 0) {
    return { ...EMPTY, notCounted };
  } else {
    lo = Math.min(...finite);
    hi = Math.max(...finite);
    if (lo === hi) {
      // One honest bar rather than a division by zero.
      lo -= 0.5;
      hi += 0.5;
    }
  }
  const bins = Math.max(1, Math.floor(spec.bins));
  const width = (hi - lo) / bins;
  if (!Number.isFinite(width) || width <= 0) {
    // An extent too wide to bin (values near ±1.8e308): count nothing rather than divide by infinity.
    return { ...EMPTY, notCounted: values.length };
  }
  const counts = new Array<number>(bins).fill(0);
  for (const value of finite) {
    if (value < lo || value > hi) {
      notCounted += 1; // outside a fixed range: never clamped into an edge bar
      continue;
    }
    // The last bin is closed, and rounding can put a value just below `hi` at index `bins`.
    const index = Math.min(bins - 1, Math.floor((value - lo) / width));
    counts[index] = (counts[index] ?? 0) + 1;
  }
  const edges = Array.from({ length: bins + 1 }, (_, i) => (i === bins ? hi : lo + i * width));
  const format = edgeFormatter(edges, locale);
  const labels = edges.slice(0, bins).map(format);
  const intervals = labels.map(
    (label, i) => `[${label}, ${format(edges[i + 1] ?? hi)}${i === bins - 1 ? ']' : ')'}`
  );
  return { labels, intervals, counts, notCounted };
}
