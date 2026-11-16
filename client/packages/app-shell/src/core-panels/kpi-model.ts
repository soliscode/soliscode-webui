/**
 * The KPI tile's model (features/kpi-tile.md T1–T6, #278): what one paint shows, as a pure function of the
 * window and the options. The tile keeps no state of its own, so a re-scope or a remount is just the next
 * window (T5).
 *
 * Written on the public panel contract only (ADR-0052 D4): this directory may import nothing but
 * `@soliscode/panel-sdk`, so the decimal formatting below is the tile's own, not `components`'.
 */
import { MAX_DECIMAL_LENGTH, type SlotRow, type SlotValue } from '@soliscode/panel-sdk';

type ChangeMode = 'percent' | 'absolute' | 'both' | 'none';
type GoodDirection = 'up' | 'down' | 'none';

export interface KpiOptions {
  readonly label: string;
  readonly prefix: string;
  readonly suffix: string;
  /** Fixed fraction digits, or undefined for the value's own (T6). */
  readonly decimals: number | undefined;
  readonly change: ChangeMode;
  readonly goodDirection: GoodDirection;
  readonly trend: boolean;
  readonly trendPoints: number;
}

type Direction = 'up' | 'down' | 'zero';
export type Tone = 'good' | 'bad' | 'neutral';

export interface KpiChange {
  /** The change as shown: the absolute part, the percent part, or `absolute (percent)`. */
  readonly text: string;
  readonly direction: Direction;
  readonly tone: Tone;
}

export interface KpiPaint {
  /** No row in the window (T2): the tile shows its empty text. */
  readonly empty: boolean;
  /** The formatted value, or the em dash when the row's value is not displayable. */
  readonly value: string;
  readonly change: KpiChange | undefined;
  /** The trend's values, oldest first; empty when there is no trend to draw (T5). */
  readonly trend: readonly number[];
}

export const EMPTY_TEXT = 'No value';
export const DASH = '—';
const MAX_OWN_DIGITS = 20;
const MAX_FLOAT_DIGITS = 6;
const MAX_TREND = 240;

const pick = <T extends string>(value: unknown, allowed: readonly T[], fallback: T): T =>
  typeof value === 'string' && (allowed as readonly string[]).includes(value)
    ? (value as T)
    : fallback;

const bounded = (value: unknown, min: number, max: number): number | undefined =>
  typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max
    ? value
    : undefined;

/** The options, each read through a guard: a config value is not trusted to fit its declaration. */
export function kpiOptions(options: Readonly<Record<string, unknown>>): KpiOptions {
  const text = (key: string): string => {
    const v = options[key];
    return typeof v === 'string' ? v : '';
  };
  return {
    label: text('label'),
    prefix: text('prefix'),
    suffix: text('suffix'),
    decimals: bounded(options['decimals'], 0, 10),
    change: pick(options['change'], ['percent', 'absolute', 'both', 'none'], 'percent'),
    goodDirection: pick(options['goodDirection'], ['up', 'down', 'none'], 'up'),
    trend: typeof options['trend'] === 'boolean' ? options['trend'] : true,
    trendPoints: bounded(options['trendPoints'], 2, MAX_TREND) ?? 60,
  };
}

const isDigit = (c: string | undefined): boolean => c !== undefined && c >= '0' && c <= '9';

/** Whether `s` is `-?digits[.digits]`: a hand scan, linear by construction (no regex to audit). */
function isPlainDecimal(s: string): boolean {
  let i = s.startsWith('-') ? 1 : 0;
  const intStart = i;
  while (isDigit(s[i])) {
    i++;
  }
  if (i === intStart) {
    return false;
  }
  if (i === s.length) {
    return true;
  }
  if (s[i] !== '.') {
    return false;
  }
  const fracStart = ++i;
  while (isDigit(s[i])) {
    i++;
  }
  return i > fracStart && i === s.length;
}

/** A decimal carrier the tile formats exactly: plain form, within the SDK's decimal length bound. */
function plainDecimal(value: SlotValue | undefined): string | undefined {
  return typeof value === 'string' && value.length <= MAX_DECIMAL_LENGTH && isPlainDecimal(value)
    ? value
    : undefined;
}

/**
 * `Intl.NumberFormat.prototype.format` on a decimal carrier STRING: the Intl.NumberFormat V3 (ES2023)
 * string overload, which keeps a decimal exact. TypeScript's lib types describe only `number | bigint`.
 */
function formatString(formatter: Intl.NumberFormat, carrier: string): string {
  return (formatter.format as unknown as (value: string) => string)(carrier);
}

function ownDigits(carrier: string): number {
  const dot = carrier.indexOf('.');
  return dot < 0 ? 0 : Math.min(carrier.length - dot - 1, MAX_OWN_DIGITS);
}

/** The fraction digits a float shows when `decimals` is unset: up to 6, as many as it needs. */
function floatDigits(value: number): number {
  const fixed = new Intl.NumberFormat('en-US', {
    maximumFractionDigits: MAX_FLOAT_DIGITS,
    useGrouping: false,
  }).format(Math.abs(value));
  const dot = fixed.indexOf('.');
  return dot < 0 ? 0 : fixed.length - dot - 1;
}

/**
 * A formatter for the VALUE: fixed fraction digits, and a minus only on a value that is negative after
 * rounding (`signDisplay: 'negative'`, ES2023), so neither `-0` nor a `-0.001` at two digits shows "-0".
 * TypeScript's ES2022 lib does not list `'negative'` yet.
 */
function valueFormatter(locale: string | undefined, digits: number): Intl.NumberFormat {
  return new Intl.NumberFormat(locale, {
    minimumFractionDigits: digits,
    maximumFractionDigits: digits,
    signDisplay: 'negative' as Intl.NumberFormatOptions['signDisplay'],
  });
}

interface Shown {
  readonly text: string;
  /** The fraction digits shown, which the absolute change follows when `decimals` is unset. */
  readonly digits: number;
}

/** The value as shown (T6), or undefined when it is not displayable (T2). */
export function formatValue(
  row: SlotRow,
  decimals: number | undefined,
  locale: string | undefined
): Shown | undefined {
  const carrier = plainDecimal(row.get('value'));
  if (carrier !== undefined) {
    const digits = decimals ?? ownDigits(carrier);
    return { text: formatString(valueFormatter(locale, digits), carrier), digits };
  }
  const n = row.num('value');
  if (n === undefined || !Number.isFinite(n)) {
    return undefined;
  }
  const digits = decimals ?? floatDigits(n);
  return { text: valueFormatter(locale, digits).format(n), digits };
}

/** Whether Intl's rounded output carries a sign: with `exceptZero`, a value that rounds to zero has none. */
function signed(formatter: Intl.NumberFormat, n: number): { text: string; nonZero: boolean } {
  const parts = formatter.formatToParts(n);
  return {
    text: parts.map((p) => p.value).join(''),
    nonZero: parts.some((p) => p.type === 'plusSign' || p.type === 'minusSign'),
  };
}

/** The change line (T3, T4), or undefined when there is none to show. */
export function changeOf(
  row: SlotRow,
  shown: Shown,
  options: KpiOptions,
  locale: string | undefined
): KpiChange | undefined {
  if (options.change === 'none') {
    return undefined;
  }
  const value = row.num('value');
  const reference = row.num('reference');
  if (
    value === undefined ||
    reference === undefined ||
    !Number.isFinite(value) ||
    !Number.isFinite(reference)
  ) {
    return undefined;
  }
  const delta = value - reference;
  // An overflowing difference is no change to show: the tile never prints "+∞".
  if (!Number.isFinite(delta)) {
    return undefined;
  }
  const digits = options.decimals ?? Math.min(shown.digits, MAX_FLOAT_DIGITS);
  const absolute = signed(
    new Intl.NumberFormat(locale, {
      minimumFractionDigits: digits,
      maximumFractionDigits: digits,
      signDisplay: 'exceptZero',
    }),
    delta
  );
  const ratio = delta / Math.abs(reference);
  // A zero reference has no percent; nor does a subnormal one, whose ratio overflows.
  const percent =
    reference === 0 || !Number.isFinite(ratio)
      ? undefined
      : signed(
          new Intl.NumberFormat(locale, {
            style: 'percent',
            minimumFractionDigits: 2,
            maximumFractionDigits: 2,
            signDisplay: 'exceptZero',
          }),
          ratio
        );
  const parts =
    options.change === 'absolute'
      ? [absolute]
      : options.change === 'percent'
        ? percent === undefined
          ? []
          : [percent]
        : percent === undefined
          ? [absolute]
          : [absolute, percent];
  const [first, second] = parts;
  if (first === undefined) {
    return undefined;
  }
  // The direction is decided AFTER rounding (T3): a change no shown part can tell from zero is zero.
  const direction: Direction = !parts.some((p) => p.nonZero) ? 'zero' : delta > 0 ? 'up' : 'down';
  const tone: Tone =
    direction === 'zero' || options.goodDirection === 'none'
      ? 'neutral'
      : (direction === 'up') === (options.goodDirection === 'up')
        ? 'good'
        : 'bad';
  return {
    text: second === undefined ? first.text : `${first.text} (${second.text})`,
    direction,
    tone,
  };
}

/** The trend's values, oldest first (T5): only with `time` bound, from the window itself. */
export function trendOf(
  rows: readonly SlotRow[],
  timeBound: boolean,
  options: KpiOptions
): number[] {
  if (!timeBound || !options.trend) {
    return [];
  }
  const values: number[] = [];
  // The window is newest first (sorted by `time`, descending): walk it until the trend is full.
  for (const row of rows) {
    if (values.length >= options.trendPoints) {
      break;
    }
    const n = row.num('value');
    if (n !== undefined && Number.isFinite(n)) {
      values.push(n);
    }
  }
  return values.length < 2 ? [] : values.reverse();
}

/** One paint (T1–T5): the window's first row, its change, and the trend. */
export function kpiPaint(
  rows: readonly SlotRow[],
  timeBound: boolean,
  options: KpiOptions,
  locale?: string
): KpiPaint {
  const row = rows[0];
  if (row === undefined) {
    return { empty: true, value: '', change: undefined, trend: [] };
  }
  const shown = formatValue(row, options.decimals, locale);
  return {
    empty: false,
    value: shown === undefined ? DASH : shown.text,
    change: shown === undefined ? undefined : changeOf(row, shown, options, locale),
    trend: trendOf(rows, timeBound, options),
  };
}

/**
 * The trend as an SVG polyline's `points` in a 100 × 100 box (stretched to the tile): evenly spaced,
 * scaled to the values' own range, a flat run through the middle.
 */
export function sparkPoints(values: readonly number[]): string {
  if (values.length < 2) {
    return '';
  }
  const min = Math.min(...values);
  const max = Math.max(...values);
  const span = max - min;
  const last = values.length - 1;
  return values
    .map((v, i) => {
      const x = (i / last) * 100;
      const y = span === 0 || !Number.isFinite(span) ? 50 : (1 - (v - min) / span) * 100;
      return `${x.toFixed(2)},${y.toFixed(2)}`;
    })
    .join(' ');
}
