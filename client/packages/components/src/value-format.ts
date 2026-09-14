/**
 * Turning a cell's value into text (ADR-0034).
 *
 * Before this existed, every surface stringified values itself — `String(value)` in the grid, and a
 * second copy of the same idea in the record view three weeks later. A column whose type the metadata
 * DECLARES was rendered as though it had none: a `timestamp` showed `1757520220197000`, a `float64`
 * showed `12.437500000000002`, and a `format` field that the schema accepts and the interpreter parses
 * was read by nobody.
 *
 * So there is one implementation, and every surface that turns a value into text calls it — cells,
 * tree labels, the clipboard, quick search, record fields. What a user sees, searches and copies
 * cannot disagree, because there is nothing left for them to disagree about.
 *
 * Slice 1 (#182) implements the TYPE defaults only. A declared `format` — the named set and the
 * structured escape hatch — arrives with metadataVersion 1.13 and widens {@link resolveFormatter}'s
 * signature then, with its first caller. A `format` parameter here that nothing could pass would be
 * the very shape this module exists to remove.
 */
import type { FieldVal } from '@soliscode/connection';

import {
  DatePatternError,
  formatWithDatePattern,
  isUsableTimeZone,
  parseDatePattern,
  type DatePattern,
} from './date-pattern.js';
import {
  PatternError,
  ROUNDING_MODES,
  formatWithPattern,
  parseNumberPattern,
  type NumberPattern,
  type RoundingMode,
} from './decimal-pattern.js';

/**
 * The object form of a column `format` (ADR-0034 §2) — a pattern plus the knobs no pattern carries.
 *
 * A discriminated union with the `intl` shape, which arrives with the slice that implements it. The
 * nesting matters: a flat object read by the mere PRESENCE of `pattern` would make `currency` and
 * `roundingMode` validate differently depending on a sibling key.
 */
export interface PatternFormatSpec {
  pattern: string;
  roundingMode?: RoundingMode;
  currency?: string;
  timeZone?: string;
}

/** Which grammar a pattern is written in (ADR-0034 §6). */
export type FormatGrammar = 'number' | 'time';

/**
 * A `format` with its grammar already chosen — the shape the renderer receives.
 *
 * The grammar is resolved ONCE, at interpret time, from the column's **declared** type in the
 * document (or from the author's `kind` where the bound table is virtual and nothing else can say).
 * It is deliberately not re-derived here from the runtime SUBSCRIBED type, because that question has
 * no honest answer: `#,##0.00` is a perfectly valid all-literal LDML pattern, so a column a virtual
 * table retypes raises no contradiction to detect — the renderer would produce literal text in every
 * cell and report success. ADR-0034 §6, and the first design review's Critical.
 *
 * The runtime type keeps exactly one job, in {@link resolveFormatter}: the compatibility fallback.
 */
export interface PatternColumnFormat extends PatternFormatSpec {
  readonly via: 'pattern';
  readonly grammar: FormatGrammar;
}

/**
 * The allow-listed `Intl` options (ADR-0034 §2), already checked when this is built.
 *
 * Deliberately not `Intl.NumberFormatOptions & Intl.DateTimeFormatOptions`: those are the whole
 * surface of two constructors, and the point of an allow-list is that publish decides what may reach
 * them. What arrives here has already been through that list, which is why the renderer can hand it
 * over without inspecting it.
 */
export type IntlFormatOptions = Readonly<Record<string, string | number | boolean>>;

/**
 * The `Intl` options an author may pass through (ADR-0034 §2's allow-list).
 *
 * An allow-list, not a spread: an unknown key is refused rather than handed to a constructor that
 * would throw at RENDER time — in a cell, on a viewer's screen, long after the author could have
 * been told. The same list is enforced at publish, in `ColumnFormats.java`, and the two are held to
 * `metadata/vectors/format/intl.json`.
 *
 * `prefix`, `suffix` and `scale` are ours and are handled separately; they are not `Intl` options.
 */
export const INTL_NUMBER_KEYS: readonly string[] = [
  'style',
  'unit',
  'unitDisplay',
  'currency',
  'currencySign',
  'signDisplay',
  'notation',
  'compactDisplay',
  'useGrouping',
  'roundingMode',
  'minimumIntegerDigits',
  'minimumFractionDigits',
  'maximumFractionDigits',
  'minimumSignificantDigits',
  'maximumSignificantDigits',
];

/** The `Intl.DateTimeFormat` options an author may pass through (ADR-0034 §2). */
export const INTL_DATE_KEYS: readonly string[] = ['dateStyle', 'timeStyle', 'timeZone'];

/** What we add on top of `Intl`, in either grammar. */
export const INTL_EXTRA_KEYS: readonly string[] = ['prefix', 'suffix', 'scale'];

/**
 * Options that make an exact value INEXACT, refused on a `DECIMAL` column (ADR-0034 §6).
 *
 * Compact notation and unit selection divide by a magnitude the reader must infer; `scale`
 * multiplies. A `DECIMAL` is a value someone chose to keep exact.
 */
const INEXACT_ON_DECIMAL: readonly string[] = ['notation', 'style', 'scale'];

/** Enumerated `Intl` values, mirroring `ColumnFormats.java` and pinned by `intl.json`. */
const INTL_VALUES: Readonly<Record<string, readonly string[]>> = {
  style: ['decimal', 'percent', 'currency', 'unit'],
  notation: ['standard', 'scientific', 'engineering', 'compact'],
  compactDisplay: ['short', 'long'],
  unitDisplay: ['short', 'long', 'narrow'],
  signDisplay: ['auto', 'never', 'always', 'exceptZero', 'negative'],
  currencySign: ['standard', 'accounting'],
  roundingMode: ROUNDING_MODES,
  dateStyle: ['full', 'long', 'medium', 'short'],
  timeStyle: ['full', 'long', 'medium', 'short'],
};

/** `Intl`'s own ranges, which differ PER KEY — a single shared range was wrong twice over. */
const INTL_RANGES: Readonly<Record<string, readonly [number, number]>> = {
  minimumIntegerDigits: [1, 21],
  minimumSignificantDigits: [1, 21],
  maximumSignificantDigits: [1, 21],
  minimumFractionDigits: [0, 100],
  maximumFractionDigits: [0, 100],
};

/**
 * Whether one `intl` option is legal — the same rules `ColumnFormats.java` applies at publish.
 *
 * Written twice on purpose, and pinned by `metadata/vectors/format/intl.json`, because the client
 * must never be MORE permissive than publish: a document the server would refuse must not render
 * here as something nobody asked for. The alternative — trusting that publish ran — is exactly the
 * assumption a client with no publish step cannot make.
 */
function isLegalIntlOption(key: string, value: unknown, columnType: number | undefined): boolean {
  if (columnType === COLUMN_TYPE.decimal && INEXACT_ON_DECIMAL.includes(key)) {
    return false;
  }
  const enumerated = INTL_VALUES[key];
  if (enumerated !== undefined) {
    return typeof value === 'string' && enumerated.includes(value);
  }
  const range = INTL_RANGES[key];
  if (range !== undefined) {
    return (
      typeof value === 'number' && Number.isInteger(value) && value >= range[0] && value <= range[1]
    );
  }
  if (key === 'currency') {
    return typeof value === 'string' && knownValues('currency').includes(value);
  }
  if (key === 'unit') {
    return typeof value === 'string' && knownValues('unit').includes(value);
  }
  if (key === 'useGrouping') {
    return typeof value === 'boolean' || typeof value === 'string';
  }
  if (key === 'timeZone') {
    return typeof value === 'string' && isUsableTimeZone(value);
  }
  return true;
}

/** Whether a resolved `intl` format would make an exact value inexact (ADR-0034 §6). */
function makesInexact(format: IntlColumnFormat): boolean {
  return (
    format.scale !== undefined ||
    INEXACT_ON_DECIMAL.some((key) => key !== 'scale' && key in format.options)
  );
}

const supportedCache = new Map<string, readonly string[]>();

/**
 * The real ISO-4217 codes and sanctioned units, from `Intl` itself.
 *
 * `Intl.supportedValuesOf` (ES2022, Safari 15.4 — below this project's 16.4 floor) knows them, and
 * the constructor does not: `new Intl.NumberFormat('en-US', { style: 'currency', currency: 'ZZZ' })`
 * happily renders `ZZZ 1.00`, because it only checks the SHAPE. The server uses `java.util.Currency`
 * for the same reason.
 */
function knownValues(kind: 'currency' | 'unit'): readonly string[] {
  let values = supportedCache.get(kind);
  if (values === undefined) {
    try {
      values = Intl.supportedValuesOf(kind);
    } catch {
      values = []; // unavailable: nothing validates, and the format degrades rather than misrenders
    }
    supportedCache.set(kind, values);
  }
  return values;
}

/**
 * Filter an `intl` option bag to what this column may legally carry.
 *
 * Returns `undefined` when anything is refused, because a format that half-applies renders something
 * nobody asked for. The column falls back to its type default instead.
 */
export function checkIntlOptions(
  options: Readonly<Record<string, unknown>>,
  columnType: number | undefined
): boolean {
  return Object.entries(options).every(([key, value]) => isLegalIntlOption(key, value, columnType));
}

/**
 * The `Intl` escape hatch: the honest home for what a fixed pattern is the wrong shape for.
 *
 * Magnitude-adaptive output (`compact` notation, unit selection) and locale-ORDERED dates — a pattern
 * fixes the field order, while `dateStyle` asks the locale to choose it, and a locale that writes the
 * day first is not rendering the same layout differently but answering a different question.
 */
export interface IntlColumnFormat {
  readonly via: 'intl';
  readonly grammar: FormatGrammar;
  readonly options: IntlFormatOptions;
  /** Ours, not `Intl`'s: text either side of the formatted value. */
  readonly prefix?: string;
  readonly suffix?: string;
  /** Ours: a multiplier applied before formatting (basis points as a percent, cents as currency). */
  readonly scale?: number;
}

/** A resolved `format` — one of the two shapes, tagged, never discriminated by a missing key. */
export type ColumnFormat = PatternColumnFormat | IntlColumnFormat;

/**
 * The protocol's column-type ordinals (doc 08). Mirrored rather than imported: `@soliscode/components`
 * may not depend on the protocol package, and these five lines have been stable since the schema was
 * written. `table-view.ts` already mirrors the same list for its filter-input mapping.
 */
export const COLUMN_TYPE = {
  string: 1,
  int64: 2,
  float64: 3,
  decimal: 4,
  bool: 5,
  timestamp: 6,
  enum: 7,
  bytes: 8,
} as const;

/**
 * The types a NUMBER pattern may be pointed at.
 *
 * `timestamp` is deliberately absent: the date grammar is a different language and arrives with its
 * own slice. Until then a pattern on a timestamp column degrades to the type default rather than
 * being read as a number pattern — which it would parse as, silently, since `yyyy-MM-dd` is a run of
 * literals to a decimal parser.
 */
const NUMERIC_TYPES: ReadonlySet<number> = new Set<number>([
  COLUMN_TYPE.int64,
  COLUMN_TYPE.float64,
  COLUMN_TYPE.decimal,
]);

/**
 * The types a DATE pattern may be pointed at.
 *
 * `int64` is here as well as in {@link NUMERIC_TYPES}, and that is the point: an integer column
 * carrying epoch microseconds is a real thing, which is why `kind: "time"` exists as an override on
 * exactly that type. Membership of both sets is what makes the check below a test of the RESOLVED
 * grammar rather than a guess from the type alone.
 */
const TEMPORAL_TYPES: ReadonlySet<number> = new Set<number>([
  COLUMN_TYPE.timestamp,
  COLUMN_TYPE.int64,
]);

/** What a resolved column can do with a value. */
export interface ColumnFormatter {
  /** What the user SEES. */
  text(value: FieldVal | undefined): string;
  /**
   * The carrier as text, for MATCHING only — never displayed.
   *
   * Quick search matches `text` OR `raw`, which is what keeps both searches working: the one for what
   * is on screen, and the one for the epoch or the exact decimal an external system quotes.
   */
  raw(value: FieldVal | undefined): string;
  /**
   * True when this column has no matchable text at all — a `BYTES` column, whose every cell renders
   * the same placeholder. Search skips it: a query of `…` would match every row and anything else
   * would match none, and a column that cannot discriminate is worse than one that is absent.
   */
  readonly opaque: boolean;
}

/** `2026-09-10 13:43:40` — a FIXED layout (locale-neutral) at the viewer's LOCAL time zone (ADR-0034 §5). */
function defaultTimestamp(micros: number): string {
  if (!Number.isFinite(micros)) {
    return '';
  }
  // FLOOR, not the truncation `Date` does implicitly: JS TimeClip truncates a negative fractional
  // millisecond toward zero, so an instant 1µs before the epoch renders as the epoch itself — a
  // second in the wrong direction, on exactly the values nobody has test data for.
  const d = new Date(Math.floor(micros / 1000));
  if (Number.isNaN(d.getTime())) {
    return '';
  }
  const pad = (n: number): string => String(n).padStart(2, '0');
  return (
    `${String(d.getFullYear())}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}` +
    ` ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
  );
}

/**
 * At most six FRACTION digits, trailing zeros trimmed.
 *
 * A bound on fraction digits and not on significant ones: a significant-digit bound would round
 * `123456.789` to `123457`, destroying the integer part in order to suppress noise in the fractional
 * one. The noise is the point — `String(12.437500000000002)` is the exact double and is not what
 * anyone means to display.
 */
function defaultFloat(value: number): string {
  if (!Number.isFinite(value)) {
    return String(value); // Infinity / NaN say so rather than rendering as a blank
  }
  // Very large or very small magnitudes render exponential from `toFixed`, and an exponent is a truer
  // answer there than twenty digits of noise — so they keep JS's own rendering.
  const magnitude = Math.abs(value);
  if (magnitude !== 0 && (magnitude >= 1e21 || magnitude < 1e-6)) {
    return String(value);
  }
  const fixed = value.toFixed(6);
  return fixed.includes('.') ? fixed.replace(/0+$/, '').replace(/\.$/, '') : fixed;
}

/**
 * Expand a decimal carrier out of exponent form, leaving everything else exactly as received.
 *
 * `BigDecimal.toString()` emits scientific notation at some scales, so a server that never intended it
 * can send `1E+10`; showing that in a price column is the same defect as showing an epoch in a
 * timestamp column. Purely textual — the carrier is a string precisely so that precision survives, and
 * `Number()` is never called on it (ADR-0034 §3).
 */
export function expandDecimal(carrier: string): string {
  // Parsed by hand rather than by one regex. The obvious pattern —
  // `^([-+]?)(\d*)(?:\.(\d*))?[eE]([-+]?\d+)$` — has two adjacent `\d*` groups separated by an
  // optional literal, which the security lint flags as potentially catastrophic backtracking
  // (`security/detect-unsafe-regex`). A cell renderer is fed values from the wire, so "the linter
  // cannot prove it is linear" is reason enough to write the four string operations instead.
  const marker = carrier.indexOf('e') >= 0 ? carrier.indexOf('e') : carrier.indexOf('E');
  if (marker < 0) {
    return carrier; // no exponent — untouched, which is the whole default
  }
  const mantissa = carrier.slice(0, marker);
  const exponentText = carrier.slice(marker + 1);
  const exponentDigits =
    exponentText.startsWith('-') || exponentText.startsWith('+')
      ? exponentText.slice(1)
      : exponentText;
  if (exponentDigits === '' || !isDigits(exponentDigits)) {
    return carrier; // not a number we recognise; the renderer is not the place to fail
  }
  // BOUND before parsing, let alone allocating. `'0'.repeat(n)` throws RangeError past the maximum
  // string length, so `1e999999999999` — a string a wire can carry, fed straight to a renderer —
  // would take out the cell, and with it the clipboard and search paths that share this call. The
  // digit-count check comes first so the parse cannot be handed an unbounded number, and a carrier
  // too extreme to expand is shown as it came rather than not at all.
  if (exponentDigits.length > MAX_EXPONENT_DIGITS) {
    return carrier;
  }
  const negative = mantissa.startsWith('-');
  const unsigned = negative || mantissa.startsWith('+') ? mantissa.slice(1) : mantissa;
  const dot = unsigned.indexOf('.');
  const intPart = dot < 0 ? unsigned : unsigned.slice(0, dot);
  const fracPart = dot < 0 ? '' : unsigned.slice(dot + 1);
  if (
    (intPart === '' && fracPart === '') ||
    (intPart !== '' && !isDigits(intPart)) ||
    (fracPart !== '' && !isDigits(fracPart))
  ) {
    return carrier;
  }
  const digits = `${intPart}${fracPart}`;
  const exponent = Number(exponentText) - fracPart.length; // where the point lands, in digits
  // A second bound, on the OUTPUT rather than the input: a modest exponent with many mantissa digits
  // still expands without limit. A number too long to read is not made readable by rendering it.
  if (Math.abs(exponent) + digits.length > MAX_EXPANDED_LENGTH) {
    return carrier;
  }
  // A leading `+` is part of the carrier, and "otherwise untouched" includes it.
  const sign = negative ? '-' : mantissa.startsWith('+') ? '+' : '';
  if (exponent >= 0) {
    return `${sign}${digits}${'0'.repeat(exponent)}`;
  }
  const shift = digits.length + exponent;
  if (shift > 0) {
    return `${sign}${digits.slice(0, shift)}.${digits.slice(shift)}`;
  }
  return `${sign}0.${'0'.repeat(-shift)}${digits}`;
}

/**
 * How much exponent this will expand — at the input, and at the output.
 *
 * Both are refusals to render rather than errors: an expansion that cannot fit in a cell has no
 * reading, and the carrier itself is the most honest thing left to show.
 */
const MAX_EXPONENT_DIGITS = 6;
const MAX_EXPANDED_LENGTH = 1_000;

/** Every character a digit, and at least one — the only test the parse above needs. */
function isDigits(text: string): boolean {
  for (const ch of text) {
    if (ch < '0' || ch > '9') {
      return false;
    }
  }
  return text.length > 0;
}

/** The identity formatter a column with no known type gets — today's behaviour, unchanged. */
const STRING_FORMATTER: ColumnFormatter = {
  text: (value) => (value === undefined ? '' : String(value)),
  raw: (value) => (value === undefined ? '' : String(value)),
  opaque: false,
};

/**
 * The formatter for a column: its declared `format` if it has a usable one, else its runtime type.
 *
 * Called ONCE per column, where the grid assigns its column set — never per cell. A streaming grid
 * repaints cells per frame, so anything resolved per-cell is resolved tens of thousands of times a
 * second, and a pattern would be re-parsed every one of them.
 *
 * **A format the client cannot use degrades to the TYPE default, never to the raw carrier.** An
 * unparseable pattern, a number pattern meeting a `string` column, a document from a newer minor —
 * all of them land on correct-and-plain rather than on the noise this module exists to remove. The
 * client has no publish step, so this is the only place that decision can be made.
 */
export function resolveFormatter(
  columnType: number | undefined,
  format?: ColumnFormat
): ColumnFormatter {
  const patterned = format === undefined ? undefined : resolvePatternFormatter(columnType, format);
  if (patterned !== undefined) {
    return patterned;
  }
  return resolveTypeFormatter(columnType);
}

/** @returns the pattern formatter, or `undefined` when this format cannot be applied here. */
function resolvePatternFormatter(
  columnType: number | undefined,
  format: ColumnFormat
): ColumnFormatter | undefined {
  // The COMPATIBILITY FALLBACK, and the only thing the runtime type decides. The grammar was chosen
  // at interpret time from the DECLARED type; if what actually arrived belongs to the other family,
  // the resolved format cannot apply and the column renders its type default.
  const family = format.grammar === 'time' ? TEMPORAL_TYPES : NUMERIC_TYPES;
  if (columnType === undefined || !family.has(columnType)) {
    return undefined;
  }
  if (format.via === 'intl') {
    return resolveIntlFormatter(format, columnType);
  }
  if (format.grammar === 'time') {
    return resolveDateFormatter(format);
  }
  const spec: PatternFormatSpec = format;
  let parsed: NumberPattern;
  // Declared below, after the pattern parses: a currency placeholder with no code would otherwise
  // render the VIEWER's currency — a different amount of money per reader, and in a currency with no
  // minor unit a different value. Publish refuses it; the client, which has no publish step, degrades.
  try {
    parsed = parseNumberPattern(spec.pattern);
  } catch (error) {
    if (error instanceof PatternError) {
      return undefined;
    }
    throw error;
  }
  if (parsed.needsCurrency && spec.currency === undefined) {
    return undefined; // see the note above: no code, no guess
  }
  const options = {
    ...(spec.roundingMode === undefined ? {} : { roundingMode: spec.roundingMode }),
    ...(spec.currency === undefined ? {} : { currency: spec.currency }),
  };
  const carrierOf = (value: FieldVal | undefined): string | undefined => {
    if (typeof value === 'string') {
      return value; // a DECIMAL: its digits, untouched, which is why it is a string
    }
    if (typeof value === 'number') {
      return String(value);
    }
    return undefined;
  };
  return {
    text: (value) => {
      const carrier = carrierOf(value);
      return carrier === undefined ? '' : formatWithPattern(parsed, carrier, options);
    },
    raw: (value) => carrierOf(value) ?? '',
    opaque: false,
  };
}

/**
 * Whether a resolved format's pattern actually parses in the grammar it was resolved as.
 *
 * The interpreter asks this before keeping a format, so that a `format` surviving interpretation is
 * one that will render. Without it a pattern could be resolved into a grammar it does not belong to
 * — `yyyy-MM-dd` on a decimal column, say — and travel all the way to the renderer before being
 * silently dropped, which makes the interpreted model disagree with what the screen shows.
 */
export function isRenderableFormat(format: ColumnFormat): boolean {
  if (format.via === 'intl') {
    // Built rather than inspected. `Intl` throws for a combination no allow-list can describe —
    // `style: 'unit'` with no `unit`, `dateStyle` beside a field option, a min above its max — and
    // the constructor is the only thing that knows them all. Building one here is the difference
    // between an author seeing the error and a viewer seeing a blank column.
    //
    // Its OWN try/catch, and a bare one: `Intl` raises `TypeError` and `RangeError` depending on
    // which rule was broken, so narrowing the way the pattern branch does — to the two error types
    // this module defines — let a `TypeError` straight through the check meant to catch it.
    try {
      buildIntl(format, 'en-US');
      return true;
    } catch {
      return false;
    }
  }
  try {
    if (format.grammar === 'time') {
      parseDatePattern(format.pattern);
      // The zone too. `Intl.DateTimeFormat` throws a RangeError for an unknown one, and the
      // formatter it would throw from sits on the cell, clipboard and quick-search paths.
      return isUsableTimeZone(format.timeZone);
    } else {
      parseNumberPattern(format.pattern);
    }
    return true;
  } catch (error) {
    if (error instanceof DatePatternError || error instanceof PatternError) {
      return false;
    }
    throw error;
  }
}

/**
 * `Intl.NumberFormat.prototype.format` applied to a decimal carrier STRING.
 *
 * The string overload is Intl.NumberFormat **V3** (ES2023), which shipped well below this project's
 * Safari ≥ 16.4 floor (A4) and is measured in ADR-0034 §3 — but TypeScript's lib types still describe
 * only `number | bigint`. The cast is confined to this one function, with the reason attached, rather
 * than spread across the call sites: passing the carrier unparsed is the entire mechanism by which a
 * `decimal` survives `Intl` exactly, and `Number(carrier)` would silently discard it.
 */
function formatCarrier(formatter: Intl.NumberFormat, carrier: string): string {
  return (formatter.format as unknown as (value: string) => string)(carrier);
}

/** Construct the `Intl` formatter a resolved `intl` format asks for. Throws exactly as `Intl` does. */
function buildIntl(
  format: IntlColumnFormat,
  locale: string
): Intl.NumberFormat | Intl.DateTimeFormat {
  return format.grammar === 'time'
    ? new Intl.DateTimeFormat(locale, format.options)
    : new Intl.NumberFormat(locale, format.options);
}

/**
 * The `Intl` formatter for a resolved `intl` format.
 *
 * A NUMBER is handed over as its carrier STRING wherever it is one, which is what keeps a `decimal`
 * exact through `Intl` — the same property §3 relies on for the pattern path's declared formats.
 * `scale` is the exception and is a multiply, which is why §6 refuses it on a decimal column: a
 * value someone chose to keep exact must not pass through a float to be rescaled.
 */
function resolveIntlFormatter(
  format: IntlColumnFormat,
  columnType: number | undefined
): ColumnFormatter | undefined {
  if (columnType === COLUMN_TYPE.decimal && makesInexact(format)) {
    // §6 refuses `notation`, `style` and `scale` on a decimal column, and both ends enforce it — but
    // only where they KNOW the type. On a virtual-backed column neither does: the derived schema
    // belongs to reconcile, so publish sees no type and the interpreter sees none either, and the
    // refusal cannot fire. Here the RUNTIME type has arrived and can, which is the compatibility
    // fallback doing exactly its job.
    //
    // `scale` is the sharpest of the three — it sends the carrier through `Number()`, so
    // `0.1234567890123456789` renders `0.12345678901234568` — but all three are refused, because the
    // rule is about a value someone chose to keep exact and not about one arithmetic operation.
    return undefined;
  }
  const locale = resolveLocale();
  let formatter: Intl.NumberFormat | Intl.DateTimeFormat;
  try {
    formatter = buildIntl(format, locale);
  } catch {
    return undefined; // an option combination `Intl` refuses; the type default wins
  }
  const prefix = format.prefix ?? '';
  const suffix = format.suffix ?? '';
  if (format.grammar === 'time') {
    const dates = formatter as Intl.DateTimeFormat;
    return {
      text: (value) =>
        typeof value === 'number' ? prefix + dates.format(dateOf(value)) + suffix : '',
      raw: (value) => (typeof value === 'number' ? String(value) : ''),
      opaque: false,
    };
  }
  const numbers = formatter as Intl.NumberFormat;
  const scale = format.scale;
  return {
    text: (value) => {
      if (typeof value === 'string') {
        // The carrier, unparsed — `Intl.NumberFormat` accepts a string and keeps its precision.
        return scale === undefined
          ? prefix + formatCarrier(numbers, value) + suffix
          : prefix + numbers.format(Number(value) * scale) + suffix;
      }
      if (typeof value === 'number') {
        return prefix + numbers.format(scale === undefined ? value : value * scale) + suffix;
      }
      return '';
    },
    raw: (value) => (typeof value === 'string' || typeof value === 'number' ? String(value) : ''),
    opaque: false,
  };
}

/** The viewer's locale, resolved once. */
let cachedLocale: string | null = null;
function resolveLocale(): string {
  cachedLocale ??= new Intl.NumberFormat().resolvedOptions().locale;
  return cachedLocale;
}

/** A `Date` from an epoch-MICROsecond carrier, floored so an instant before the epoch stays before it. */
function dateOf(micros: number): Date {
  return new Date(Math.floor(micros / 1000));
}

/** A date formatter: the carrier is epoch MICROseconds, and `raw` is that number, as digits. */
function resolveDateFormatter(format: PatternColumnFormat): ColumnFormatter | undefined {
  let parsed: DatePattern;
  try {
    parsed = parseDatePattern(format.pattern);
  } catch (error) {
    if (error instanceof DatePatternError) {
      return undefined;
    }
    throw error;
  }
  const options = format.timeZone === undefined ? {} : { timeZone: format.timeZone };
  return {
    text: (value) =>
      typeof value === 'number' ? formatWithDatePattern(parsed, value, options) : '',
    // The epoch itself — what an external system or a support ticket quotes, and the reason quick
    // search matches `raw` as well as `text`.
    raw: (value) => (typeof value === 'number' ? String(value) : ''),
    opaque: false,
  };
}

/** The formatter for a column with no usable `format`, by its runtime SUBSCRIBED type. */
function resolveTypeFormatter(columnType: number | undefined): ColumnFormatter {
  switch (columnType) {
    case COLUMN_TYPE.timestamp:
      return {
        // The carrier is int64 epoch MICROseconds (the FieldMap convention), decoded to a JS number.
        text: (value) => (typeof value === 'number' ? defaultTimestamp(value) : ''),
        // The epoch itself, which is what a support ticket or an external system quotes.
        raw: (value) => (typeof value === 'number' ? String(value) : ''),
        opaque: false,
      };
    case COLUMN_TYPE.float64:
      return {
        text: (value) => (typeof value === 'number' ? defaultFloat(value) : ''),
        raw: (value) => (typeof value === 'number' ? String(value) : ''),
        opaque: false,
      };
    case COLUMN_TYPE.decimal:
      return {
        text: (value) => (typeof value === 'string' ? expandDecimal(value) : ''),
        // VERBATIM, exponent form included: `text` shows it expanded, so the two together match a
        // user searching either way — the one case where they deliberately differ.
        raw: (value) => (typeof value === 'string' ? value : ''),
        opaque: false,
      };
    case COLUMN_TYPE.bytes:
      return {
        text: (value) => (value === undefined ? '' : '…'),
        raw: () => '', // nothing to match; see `opaque`
        opaque: true,
      };
    case COLUMN_TYPE.int64:
    case COLUMN_TYPE.bool:
    case COLUMN_TYPE.string:
    case COLUMN_TYPE.enum:
    default:
      return STRING_FORMATTER;
  }
}
