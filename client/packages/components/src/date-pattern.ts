/**
 * The Unicode LDML date pattern engine (ADR-0034 §2, UTS #35).
 *
 * A `format` on a `timestamp` column is a pattern of field symbols — `yyyy-MM-dd HH:mm:ss`,
 * `EEEE, d MMMM yyyy`, `h:mm:ss a` — in the vocabulary `date-fns` and Luxon implement and that
 * `SimpleDateFormat` made familiar long before either.
 *
 * **Everything calendar-shaped is asked of `Intl.DateTimeFormat`, never computed.** Which day it is
 * in Tokyo, what September is called in French, whether London is on summer time: all of that is
 * locale and zone data, and re-deriving it here would mean shipping a copy of the time-zone database
 * and the CLDR. What this module does is choose the fields, ask for each one, and assemble them in
 * the order the pattern gives — which is exactly the part `Intl` cannot do, because its own output
 * order is locale-chosen and a pattern is a fixed layout.
 *
 * Two things are ours because `Intl` has no answer for them:
 *
 * - **Zero-padding.** `minute: '2-digit'` is silently ignored unless an `hour` is also requested, so
 *   widths are applied here, to ASCII digits from a `latn` formatter, and the result is mapped onto
 *   the display locale's own digits afterwards. Asking the display locale for `03` and padding THAT
 *   would prepend an ASCII zero to a Devanagari numeral.
 * - **Sub-millisecond fields.** A `TIMESTAMP` carries epoch MICROseconds and `Date` cannot hold them,
 *   so `S` beyond three digits is read from the carrier directly. It is also the one thing the ICU
 *   oracle cannot check (§6), which is why those vectors are authored by hand.
 *
 * The subset is deliberate: a symbol `Intl` has no field for is REJECTED at publish, not
 * approximated. An approximated date field is a wrong date, and a wrong date is worse than a refused
 * pattern.
 */

/** A parsed pattern: pure data, so it can be resolved once per column and reused per cell. */
export interface DatePattern {
  readonly tokens: readonly DateToken[];
}

type DateToken =
  | { readonly kind: 'literal'; readonly text: string }
  | { readonly kind: 'field'; readonly symbol: string; readonly width: number };

/** A pattern that does not parse. Publish rejects; the client degrades to the type default. */
export class DatePatternError extends Error {}

/**
 * The field symbols this engine renders, with the widths each accepts.
 *
 * Every one of these resolves through an `Intl.DateTimeFormat` option or through arithmetic on a
 * value `Intl` supplies. The omissions are the point — see {@link UNSUPPORTED_SYMBOLS}.
 */
const FIELD_WIDTHS: Record<string, number> = {
  G: 5, // era: 1-3 short, 4 long, 5 narrow
  y: 9, // year
  Q: 2, // quarter, NUMERIC only (no `Intl` field supplies quarter names)
  M: 5, // month: 1-2 numeric, 3 short, 4 long, 5 narrow
  d: 2, // day of month
  E: 5, // weekday: 1-3 short, 4 long, 5 narrow
  a: 4, // day period
  h: 2, // hour 1-12
  H: 2, // hour 0-23
  K: 2, // hour 0-11
  k: 2, // hour 1-24
  m: 2, // minute
  s: 2, // second
  S: 9, // fractional second — from the MICROS carrier, not from `Date`
  z: 4, // zone name: 1-3 short, 4 long
  Z: 4, // zone offset: 1-3 `+0000`, 4 `GMT+00:00`
  X: 3, // zone offset, ISO: `Z` when zero
};

/**
 * LDML symbols this engine refuses, with the reason an author sees.
 *
 * All are reserved pattern letters, so leaving them out of {@link FIELD_WIDTHS} would make them
 * literals — `D` would render a literal `D` — which is the silent-wrong-answer shape this project
 * keeps finding. They are refused by NAME instead.
 */
const UNSUPPORTED_SYMBOLS: Record<string, string> = {
  D: 'day-of-year',
  F: 'day-of-week-in-month',
  w: 'week-of-year',
  W: 'week-of-month',
  e: 'local day-of-week',
  c: 'stand-alone day-of-week',
  v: 'generic time zone',
  V: 'time-zone id',
  O: 'localized GMT offset',
  A: 'milliseconds-in-day',
  u: 'extended year',
  U: 'cyclic year',
  r: 'related year',
  g: 'modified Julian day',
  b: 'extended day period',
  B: 'flexible day period',
  j: 'locale hour',
  J: 'locale hour, no day period',
  C: 'locale hour, preferred',
  L: 'stand-alone month',
  q: 'stand-alone quarter',
  Y: 'week-based year',
};

function isPatternLetter(ch: string): boolean {
  return (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
}

/** Parse an LDML date pattern. Throws {@link DatePatternError} on anything this engine cannot render. */
export function parseDatePattern(src: string): DatePattern {
  if (src === '') {
    throw new DatePatternError('empty pattern');
  }
  if (src.length > MAX_PATTERN_LENGTH) {
    throw new DatePatternError(`pattern is longer than ${String(MAX_PATTERN_LENGTH)} characters`);
  }
  const tokens: DateToken[] = [];
  let literal = '';
  let i = 0;
  let fields = 0;
  const flush = (): void => {
    if (literal !== '') {
      tokens.push({ kind: 'literal', text: literal });
      literal = '';
    }
  };
  while (i < src.length) {
    const ch = src.charAt(i);
    if (ch === "'") {
      // A quoted run. `''` is one apostrophe, both inside a run and outside it.
      if (src.charAt(i + 1) === "'") {
        literal += "'";
        i += 2;
        continue;
      }
      i += 1;
      for (;;) {
        if (i >= src.length) {
          throw new DatePatternError('unterminated quote in pattern');
        }
        if (src.charAt(i) === "'") {
          if (src.charAt(i + 1) === "'") {
            literal += "'";
            i += 2;
            continue;
          }
          break;
        }
        literal += src.charAt(i);
        i += 1;
      }
      i += 1; // the closing quote
      continue;
    }
    if (!isPatternLetter(ch)) {
      literal += ch;
      i += 1;
      continue;
    }
    let width = 0;
    while (src.charAt(i + width) === ch) {
      width += 1;
    }
    const reason = UNSUPPORTED_SYMBOLS[ch];
    if (reason !== undefined) {
      throw new DatePatternError(
        `\`${ch}\` (${reason}) is not a field this framework renders; quote it (\`'${ch}'\`) for a literal`
      );
    }
    const max = FIELD_WIDTHS[ch];
    if (max === undefined) {
      throw new DatePatternError(
        `\`${ch}\` is a reserved pattern letter with no meaning; quote it (\`'${ch}'\`) for a literal`
      );
    }
    if (width > max) {
      throw new DatePatternError(`\`${ch}\` accepts at most ${String(max)} repetitions`);
    }
    flush();
    tokens.push({ kind: 'field', symbol: ch, width });
    fields += 1;
    i += width;
  }
  flush();
  if (fields === 0) {
    // An all-literal date pattern renders the same text for every row. ICU allows it; an author who
    // wrote one has made a mistake with a plausible-looking output, which is the worst kind to ship.
    throw new DatePatternError('pattern has no date fields');
  }
  return { tokens };
}

/** Mirrors `FormatPattern.MAX_LENGTH` on the server, and `MAX_PATTERN_LENGTH` in the decimal engine. */
const MAX_PATTERN_LENGTH = 200;

/* ---------------------------------------------------------------- rendering */

/** Options a pattern cannot carry — ADR-0034 §2's object form. */
export interface DateFormatOptions {
  readonly locale?: string;
  /** An IANA zone. Absent means the viewer's own, which is the default a reader expects. */
  readonly timeZone?: string;
}

/** The calendar fields of one instant, in one zone — everything but the sub-second part. */
interface CalendarFields {
  year: number;
  month: number;
  day: number;
  hour: number;
  minute: number;
  second: number;
}

const NUMERIC_OPTIONS: Intl.DateTimeFormatOptions = {
  year: 'numeric',
  month: 'numeric',
  day: 'numeric',
  hour: 'numeric',
  minute: 'numeric',
  second: 'numeric',
  hourCycle: 'h23',
  era: 'short',
};

const numericCache = new Map<string, Intl.DateTimeFormat>();
const namedCache = new Map<string, Intl.DateTimeFormat>();
const digitCache = new Map<string, readonly string[]>();

/**
 * The numeric calendar fields, in ASCII, from the DISPLAY LOCALE's own calendar.
 *
 * Two halves, and both matter. `numberingSystem: 'latn'` forces ASCII so the values can be parsed and
 * padded as numbers, with the locale's own digits substituted at the very end — requesting them in
 * the display numbering system and padding the result would prepend an ASCII `0` to a Devanagari
 * numeral. But the LOCALE is kept, because the calendar travels with it: `th-TH` resolves to the
 * Buddhist calendar, where this instant is the year 2568. Reading the year from a fixed `en-US` while
 * reading the era from the display locale produced `พ.ศ. 2025` — a Buddhist era beside a Gregorian
 * year, which is not a date in any calendar.
 */
function calendarFields(date: Date, locale: string, timeZone: string | undefined): CalendarFields {
  const key = `${locale}|${timeZone ?? ''}`;
  let formatter = numericCache.get(key);
  if (formatter === undefined) {
    formatter = new Intl.DateTimeFormat(locale, {
      ...NUMERIC_OPTIONS,
      numberingSystem: 'latn',
      ...(timeZone === undefined ? {} : { timeZone }),
    });
    numericCache.set(key, formatter);
  }
  const found: Record<string, string> = {};
  for (const part of formatter.formatToParts(date)) {
    found[part.type] = part.value;
  }
  return {
    year: Number(found['year'] ?? '0'),
    month: Number(found['month'] ?? '1'),
    day: Number(found['day'] ?? '1'),
    // `h23` renders midnight as `24` in some environments; normalise so arithmetic below is safe.
    hour: Number(found['hour'] ?? '0') % 24,
    minute: Number(found['minute'] ?? '0'),
    second: Number(found['second'] ?? '0'),
  };
}

/**
 * A name field read with `format()` rather than by picking one part out of `formatToParts`.
 *
 * Some locales attach required text to a field and `formatToParts` hands it back separately: every
 * month width in `ja-JP` is `[{month: '9'}, {literal: '月'}]`, so the `month` part alone renders `9`
 * and loses the character that makes it a month. With exactly one field requested, the whole
 * formatted string IS the field, counter included.
 *
 * Used for the SHORT and LONG widths only. The NARROW width wants the bare part — `MMMMM` in `ja-JP`
 * is `9`, not `9月` — and in a locale with no attached text the two are identical anyway, so the
 * split costs nothing outside the locales that need it.
 */
function soloField(
  date: Date,
  locale: string,
  timeZone: string | undefined,
  options: Intl.DateTimeFormatOptions
): string {
  const key = `solo|${locale}|${timeZone ?? ''}|${JSON.stringify(options)}`;
  let formatter = namedCache.get(key);
  if (formatter === undefined) {
    formatter = new Intl.DateTimeFormat(locale, {
      ...options,
      ...(timeZone === undefined ? {} : { timeZone }),
    });
    namedCache.set(key, formatter);
  }
  return formatter.format(date);
}

/** One named field that needs a companion to render at all (era, day period, zone name). */
function namedField(
  date: Date,
  locale: string,
  timeZone: string | undefined,
  options: Intl.DateTimeFormatOptions,
  type: Intl.DateTimeFormatPartTypes
): string {
  const key = `${locale}|${timeZone ?? ''}|${JSON.stringify(options)}`;
  let formatter = namedCache.get(key);
  if (formatter === undefined) {
    formatter = new Intl.DateTimeFormat(locale, {
      ...options,
      ...(timeZone === undefined ? {} : { timeZone }),
    });
    namedCache.set(key, formatter);
  }
  return formatter.formatToParts(date).find((part) => part.type === type)?.value ?? '';
}

/**
 * The display locale's ten digits, asked for one at a time.
 *
 * A MAP rather than an offset from the zero digit, because a numbering system need not occupy ten
 * contiguous code points: `hanidec` is 〇一二三四五六七八九, which are scattered, and offsetting from
 * 〇 produces punctuation. Ten `format` calls, once per locale, and then a lookup per digit.
 */
function digitsOf(locale: string): readonly string[] {
  let digits = digitCache.get(locale);
  if (digits === undefined) {
    const formatter = new Intl.NumberFormat(locale, { useGrouping: false });
    digits = Array.from({ length: 10 }, (_, i) => formatter.format(i));
    digitCache.set(locale, digits);
  }
  return digits;
}

function localiseDigits(ascii: string, digits: readonly string[]): string {
  if (digits[0] === '0') {
    return ascii; // already Latin; nothing to map
  }
  let out = '';
  for (const ch of ascii) {
    out += ch >= '0' && ch <= '9' ? (digits[ch.charCodeAt(0) - 48] ?? ch) : ch;
  }
  return out;
}

function pad(value: number, width: number): string {
  return String(Math.abs(value)).padStart(width, '0');
}

/**
 * The zone's offset from UTC at this instant, in minutes.
 *
 * Read from `Intl`'s own `longOffset` name (`GMT+05:30`, or a bare `GMT` at zero) rather than
 * computed, so that historical offsets and summer time come from the same data everything else here
 * does.
 */
function offsetSeconds(date: Date, timeZone: string | undefined): number {
  // Asked in a FIXED locale, because the offset belongs to the zone and the instant and not to the
  // reader. The display locale renders the same fact as `GMT-04:00`, `UTC−04:00` (with U+2212, not a
  // hyphen) or `غرينتش-٠٤:٠٠`, and a parser written against one of those silently returns zero for
  // the others — every non-UTC offset rendering as `+0000`.
  const text = namedField(
    date,
    'en-US',
    timeZone,
    { timeZoneName: 'longOffset', hour: 'numeric' },
    'timeZoneName'
  );
  // Parsed by hand rather than by one regex. The obvious pattern —
  // `GMT([+-])(\d{2}):(\d{2})(?::(\d{2}))?` — carries an optional group after two fixed-width ones,
  // which the security lint flags as potentially catastrophic backtracking
  // (`security/detect-unsafe-regex`). The same reasoning as `expandDecimal`: "the linter cannot prove
  // it is linear" is reason enough to write the handful of string operations instead.
  //
  // Seconds are optional and real: before standard time was adopted, zones sat at offsets like
  // Asia/Kolkata's +05:21:10, and `Intl` reports them. Reading only hours and minutes renders such an
  // instant ten seconds out — quietly, and only for dates nobody tests.
  const sign = text.indexOf('+') >= 0 ? '+' : text.indexOf('-') >= 0 ? '-' : '';
  if (sign === '') {
    return 0; // a bare `GMT`
  }
  const digits = text.slice(text.indexOf(sign) + 1);
  const parts = digits.split(':');
  const value = (at: number): number => {
    const piece = parts[at];
    return piece === undefined || !/^\d{1,2}$/.test(piece) ? 0 : Number(piece);
  };
  const seconds = value(0) * 3600 + value(1) * 60 + value(2);
  return sign === '-' ? -seconds : seconds;
}

/** `+0530`, `+05:30`, `Z` — the shapes `Z` and `X` ask for, with seconds only when a zone has them. */
function renderOffset(totalSeconds: number, symbol: string, width: number): string {
  if (symbol === 'X' && totalSeconds === 0) {
    return 'Z'; // what makes `X` the ISO form rather than `Z`'s
  }
  const sign = totalSeconds < 0 ? '-' : '+';
  const abs = Math.abs(totalSeconds);
  const hh = pad(Math.trunc(abs / 3600), 2);
  const mm = pad(Math.trunc(abs / 60) % 60, 2);
  const ss = abs % 60;
  // `Z` carries a zone's odd historical seconds; `X` is the ISO form and truncates to minutes, which
  // is ICU's split too: Asia/Kolkata in 1900 is `+052110` under `Z` and `+0521` under `X`.
  const tail = ss === 0 ? '' : pad(ss, 2);
  if (symbol === 'Z') {
    return width >= 4 ? `GMT${sign}${hh}:${mm}` : `${sign}${hh}${mm}${tail}`;
  }
  if (width === 1) {
    return Number(mm) === 0 ? `${sign}${hh}` : `${sign}${hh}${mm}`;
  }
  return width === 2 ? `${sign}${hh}${mm}` : `${sign}${hh}:${mm}`;
}

/** The sub-second part of the carrier, as six digits — the reason a timestamp is micros. */
function fractionDigits(micros: number, width: number): string {
  const sub = ((micros % 1_000_000) + 1_000_000) % 1_000_000;
  const six = String(sub).padStart(6, '0');
  return width <= 6 ? six.slice(0, width) : six + '0'.repeat(width - 6);
}

/** `Intl` name widths, by LDML repetition count. */
function nameWidth(width: number): 'short' | 'long' | 'narrow' {
  if (width >= 5) {
    return 'narrow';
  }
  return width === 4 ? 'long' : 'short';
}

/**
 * Render an epoch-microsecond carrier through a parsed pattern.
 *
 * Field by field, in the pattern's order — which is the whole reason this exists rather than a call
 * to `Intl.DateTimeFormat.format`, whose output order belongs to the locale.
 */
export function formatWithDatePattern(
  pattern: DatePattern,
  micros: number,
  options: DateFormatOptions = {}
): string {
  if (!Number.isFinite(micros)) {
    return '';
  }
  const locale = options.locale ?? resolveLocale();
  const zone = options.timeZone;
  // FLOOR, not the truncation `Date` does implicitly: JS TimeClip truncates a negative fractional
  // millisecond toward zero, so an instant 1µs before the epoch would land on the epoch itself.
  const date = new Date(Math.floor(micros / 1000));
  if (Number.isNaN(date.getTime())) {
    return '';
  }
  if (!isUsableTimeZone(zone)) {
    // `Intl.DateTimeFormat` throws a RangeError for an unknown zone, and this call sits on the cell,
    // clipboard and quick-search paths. A renderer is not the place to discover a bad declaration.
    return '';
  }
  const fields = calendarFields(date, locale, zone);
  const zero = digitsOf(locale);
  let out = '';

  for (const token of pattern.tokens) {
    if (token.kind === 'literal') {
      out += token.text;
      continue;
    }
    const { symbol, width } = token;
    switch (symbol) {
      case 'G':
        out += namedField(date, locale, zone, { era: nameWidth(width), year: 'numeric' }, 'era');
        break;
      case 'y': {
        // `yy` is the last two digits; every other width pads to it. That asymmetry is LDML's.
        const year = width === 2 ? fields.year % 100 : fields.year;
        out += localiseDigits(pad(year, width === 2 ? 2 : width), zero);
        break;
      }
      case 'Q':
        out += localiseDigits(pad(Math.floor((fields.month - 1) / 3) + 1, width), zero);
        break;
      case 'M':
        out +=
          width >= 5
            ? namedField(date, locale, zone, { month: 'narrow' }, 'month')
            : width >= 3
              ? soloField(date, locale, zone, { month: nameWidth(width) })
              : localiseDigits(pad(fields.month, width), zero);
        break;
      case 'd':
        out += localiseDigits(pad(fields.day, width), zero);
        break;
      case 'E':
        out +=
          width >= 5
            ? namedField(date, locale, zone, { weekday: 'narrow' }, 'weekday')
            : soloField(date, locale, zone, { weekday: nameWidth(width) });
        break;
      case 'a':
        out += namedField(date, locale, zone, { hour: 'numeric', hour12: true }, 'dayPeriod');
        break;
      case 'H':
        out += localiseDigits(pad(fields.hour, width), zero);
        break;
      case 'k':
        out += localiseDigits(pad(fields.hour === 0 ? 24 : fields.hour, width), zero);
        break;
      case 'h':
        out += localiseDigits(pad(fields.hour % 12 === 0 ? 12 : fields.hour % 12, width), zero);
        break;
      case 'K':
        out += localiseDigits(pad(fields.hour % 12, width), zero);
        break;
      case 'm':
        out += localiseDigits(pad(fields.minute, width), zero);
        break;
      case 's':
        out += localiseDigits(pad(fields.second, width), zero);
        break;
      case 'S':
        out += localiseDigits(fractionDigits(micros, width), zero);
        break;
      case 'z':
        out += namedField(
          date,
          locale,
          zone,
          { timeZoneName: width >= 4 ? 'long' : 'short', hour: 'numeric' },
          'timeZoneName'
        );
        break;
      case 'Z':
      case 'X':
        out += renderOffset(offsetSeconds(date, zone), symbol, width);
        break;
      default:
        break; // unreachable: parse rejects every other symbol
    }
  }
  return out;
}

const zoneCache = new Map<string, boolean>();

/** Whether `Intl` recognises this zone. Publish rejects an unknown one; the client must not throw. */
export function isUsableTimeZone(timeZone: string | undefined): boolean {
  if (timeZone === undefined) {
    return true;
  }
  let usable = zoneCache.get(timeZone);
  if (usable === undefined) {
    try {
      new Intl.DateTimeFormat('en-US', { timeZone });
      usable = true;
    } catch {
      usable = false;
    }
    zoneCache.set(timeZone, usable);
  }
  return usable;
}

let cachedLocale: string | null = null;
function resolveLocale(): string {
  cachedLocale ??= new Intl.DateTimeFormat().resolvedOptions().locale;
  return cachedLocale;
}
