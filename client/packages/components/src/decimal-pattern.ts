/**
 * The ICU/CLDR decimal pattern engine (ADR-0034 §2, §3).
 *
 * A `format` on a numeric column is a pattern — `#,##0.00`, `+#,##0.0;-#,##0.0`, `¤#,##0.00` — in the
 * grammar `java.text.DecimalFormat` and ICU4J implement and a great many people already know. This
 * module parses one and renders a value through it.
 *
 * It does NOT delegate to `Intl.NumberFormat`, and the reason is the grammar rather than preference:
 * no `Intl` option expresses a distinct negative subpattern, a rounding increment, pad-to-width, or
 * interleaved literal text. What it does borrow from `Intl` is everything locale-shaped — the group
 * and decimal separators, the minus sign, the currency display, and the DIGITS themselves — because
 * those are data we have no business hard-coding (ADR-0034 §3: the pattern owns layout, the locale
 * owns symbols).
 *
 * Every arithmetic step runs on the carrier STRING. A `decimal` arrives as a string precisely so that
 * precision survives a value JS cannot represent, and `Number()` is never called on it — not to
 * rescale, not to round, not to compare. `0.1234567890123456789` formats from its own digits.
 *
 * Correctness here is pinned by `metadata/vectors/format/decimal.json`, whose expectations are
 * generated from ICU4J 77.1 and re-rendered by it in the Java `FormatVectorTest`. That is deliberate:
 * an earlier table in ADR-0034 written from memory had four rows wrong.
 */

/** ECMA-402 rounding-mode names (ADR-0034 §2 — named for the client, where rendering happens). */
export type RoundingMode =
  | 'halfExpand'
  | 'halfEven'
  | 'halfTrunc'
  | 'halfCeil'
  | 'halfFloor'
  | 'expand'
  | 'trunc'
  | 'ceil'
  | 'floor';

export const ROUNDING_MODES: readonly string[] = [
  'halfExpand',
  'halfEven',
  'halfTrunc',
  'halfCeil',
  'halfFloor',
  'expand',
  'trunc',
  'ceil',
  'floor',
];

/** True for a string that names a rounding mode — the publish validator's list, shared with the client. */
export function isRoundingMode(value: string): value is RoundingMode {
  return ROUNDING_MODES.includes(value);
}

/** Where a `*` pad inserts its filler, by where the `*` sits in the subpattern. */
type PadPosition = 'beforePrefix' | 'afterPrefix' | 'beforeSuffix' | 'afterSuffix';

/**
 * One piece of a prefix or suffix.
 *
 * A literal is text as written; everything else is resolved against the locale at format time, which
 * is why they survive parsing as marks rather than as characters. `¤` is not the character `¤` and is
 * not `$` either — it is "whatever this locale calls this currency".
 */
type AffixAtom =
  | { readonly kind: 'literal'; readonly text: string }
  | { readonly kind: 'currency'; readonly wide: boolean }
  | { readonly kind: 'percent' }
  | { readonly kind: 'permille' }
  | { readonly kind: 'minus' }
  | { readonly kind: 'plus' };

interface SubPattern {
  readonly prefix: readonly AffixAtom[];
  readonly suffix: readonly AffixAtom[];
}

/** A parsed pattern: pure data, so it can be resolved once per column and reused per cell. */
export interface NumberPattern {
  readonly positive: SubPattern;
  /** `null` when the pattern declares no `;` half — the negative form is then the locale minus + the positive affixes. */
  readonly negative: SubPattern | null;
  readonly minInt: number;
  /** The integer-place count. Greater than `minInt` under `E` means ENGINEERING notation. */
  readonly maxInt: number;
  /** `0.` — a pattern ending in a bare separator shows it even with no fraction digits. */
  readonly alwaysShowDecimal: boolean;
  readonly minFrac: number;
  readonly maxFrac: number;
  /** 0 when the pattern is not in significant-digit mode (`@`). */
  readonly minSig: number;
  readonly maxSig: number;
  /** A decimal string such as `"0.05"`, or `null`. Mutually exclusive with significant digits. */
  readonly roundingIncrement: string | null;
  /** 0 for no grouping. */
  readonly groupingSize: number;
  /** 0 when the pattern gives only one `,` position. */
  readonly secondaryGroupingSize: number;
  /** 1, 100 (`%`) or 1000 (`‰`). */
  readonly multiplier: number;
  readonly scientific: boolean;
  readonly minExponentDigits: number;
  readonly explicitExponentSign: boolean;
  readonly padChar: string | null;
  readonly padPosition: PadPosition;
  /** ICU `formatWidth`: the pattern's own length, excluding the pad specifier. */
  readonly formatWidth: number;
  /** True when any affix carries `¤` — publish requires a currency code exactly then (ADR-0034 §6). */
  readonly needsCurrency: boolean;
}

/**
 * The widest number this will lay out, digits and zero-padding together.
 *
 * A cell has no reading for a thousand-digit number, so the bound costs nothing real — but it must be
 * a REFUSAL rather than a truncation, because a truncated expansion is a different number wearing the
 * right shape.
 */
const MAX_LAID_OUT_DIGITS = 1_000;

/** The longest pattern worth accepting. Mirrors `FormatPattern.MAX_LENGTH` on the server. */
const MAX_PATTERN_LENGTH = 200;

/** A pattern that does not parse. Publish rejects; the client degrades to the type default. */
export class PatternError extends Error {}

/* ------------------------------------------------------------------ parsing */

/**
 * Read an affix, stopping at the first character that belongs to the number itself.
 *
 * Quoting is ICU's: `'` opens a literal run, `''` is one apostrophe. Inside quotes nothing is special,
 * which is the whole reason `0.0'%'` shows a percent sign without multiplying by a hundred — the
 * single most useful thing in the grammar for a column that is already a percentage.
 */
function readAffix(
  src: string,
  from: number
): { atoms: AffixAtom[]; next: number; pad?: string; padAfter?: number } {
  const atoms: AffixAtom[] = [];
  let literal = '';
  let i = from;
  let pad: string | undefined;
  // How many atoms already stood to the left of the `*`. Asking `atoms.length` once the whole affix
  // is read gives the wrong answer for `*_USD####`, where the pad leads and the literal follows:
  // ICU pads BEFORE the prefix there (`___USD1`), not between prefix and digits.
  let padAfter: number | undefined;
  const flush = (): void => {
    if (literal !== '') {
      atoms.push({ kind: 'literal', text: literal });
      literal = '';
    }
  };
  while (i < src.length) {
    const ch = src.charAt(i);
    if (ch === "'") {
      if (src.charAt(i + 1) === "'") {
        literal += "'";
        i += 2;
        continue;
      }
      i += 1;
      for (;;) {
        if (i >= src.length) {
          throw new PatternError('unterminated quote in pattern');
        }
        if (src.charAt(i) === "'") {
          if (src.charAt(i + 1) === "'") {
            // An escaped apostrophe INSIDE a quoted run. Treating the pair as close-then-reopen
            // reads `'it''s'` as `it` + `s` and loses the apostrophe entirely — `12.3its`.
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
    if (ch === '#' || ch === '@' || ch === '.' || ch === ',' || (ch >= '0' && ch <= '9')) {
      // Every character the NUMBER part is built from ends the affix. Two of these were missing:
      //
      //  - any digit, not just `0` — a bare `5` sets a rounding increment and a literal five is
      //    written `'5'`, so breaking only on `0` let `5@@` parse as the prefix `5` plus `@@`;
      //  - `.` and `,` — `.0` is a fraction-only pattern, and reading the `.` as a literal prefix
      //    instead rendered `.1235` for 1234.5678 rather than `1234.6`. That one is worse than a
      //    wrongly-accepted pattern: both parsers accepted it and gave it a different MEANING than
      //    ICU, which an accept/reject comparison cannot see.
      //
      // A `.` or `,` reached AFTER the number is then unreachable as an affix character, so the
      // suffix scan stops and `parseSubpattern` reports it — which is ICU's "unquoted special
      // character" for `0%.`, and the reason a literal one must be quoted: `0'.'`.
      break;
    }
    if (ch === '*') {
      let filler = src.charAt(i + 1);
      let width = 2;
      if (filler === "'") {
        // `*'a'#0` quotes the pad character. `*'#,##0.00` therefore opens a quote that never
        // closes, and ICU says so rather than padding with an apostrophe.
        const close = src.indexOf("'", i + 2);
        if (close < 0) {
          throw new PatternError('unterminated quote after pad specifier `*`');
        }
        filler = src.slice(i + 2, close);
        if (filler.length !== 1) {
          throw new PatternError('a pad specifier takes exactly one character');
        }
        width = close - i + 1;
      }
      if (filler === '') {
        throw new PatternError('pad specifier `*` needs a pad character');
      }
      if (pad !== undefined) {
        throw new PatternError('at most one pad specifier per subpattern');
      }
      flush();
      pad = filler;
      padAfter = atoms.length;
      i += width;
      continue;
    }
    if (ch === '¤') {
      flush();
      const wide = src.charAt(i + 1) === '¤';
      atoms.push({ kind: 'currency', wide });
      i += wide ? 2 : 1;
      continue;
    }
    if (ch === '%') {
      flush();
      atoms.push({ kind: 'percent' });
      i += 1;
      continue;
    }
    if (ch === '‰') {
      flush();
      atoms.push({ kind: 'permille' });
      i += 1;
      continue;
    }
    if (ch === '-') {
      flush();
      atoms.push({ kind: 'minus' });
      i += 1;
      continue;
    }
    if (ch === '+') {
      flush();
      atoms.push({ kind: 'plus' });
      i += 1;
      continue;
    }
    if (ch === ';') {
      break;
    }
    literal += ch;
    i += 1;
  }
  flush();
  if (pad !== undefined && padAfter !== 0 && padAfter !== atoms.length) {
    // ICU allows the pad in one of four places — before or after the prefix, before or after the
    // suffix — so within an affix it must sit at one END. `0*_a` (start of the suffix) and `a*_0`
    // (end of the prefix) are both fine; `a*5a` puts it in the middle, which names no position.
    throw new PatternError('a pad specifier must begin or end its prefix or suffix');
  }
  return pad === undefined ? { atoms, next: i } : { atoms, next: i, pad, padAfter };
}

interface NumberPart {
  minInt: number;
  maxInt: number;
  alwaysShowDecimal: boolean;
  minFrac: number;
  maxFrac: number;
  minSig: number;
  maxSig: number;
  roundingIncrement: string | null;
  groupingSize: number;
  secondaryGroupingSize: number;
  scientific: boolean;
  minExponentDigits: number;
  explicitExponentSign: boolean;
  next: number;
}

/**
 * Read the digit skeleton — everything from the first `0`/`#`/`@` to the end of the number.
 *
 * The two forms are mutually exclusive by ICU's own rule and by arithmetic: `@@##` asks to round to a
 * count of SIGNIFICANT digits and `0.00` to a count of FRACTION digits, and a value rounded to both is
 * rounded to whichever is tighter — an answer no one asked for. `roundingIncrement` is a third
 * strategy again, and is spelled by putting a non-zero digit in the skeleton (`#,##0.05`).
 */
function readNumber(src: string, from: number): NumberPart {
  let i = from;
  let intPart = '';
  let fracPart = '';
  let sawDot = false;
  const groupPositions: number[] = [];
  while (i < src.length) {
    const ch = src.charAt(i);
    if (ch === '0' || ch === '#' || ch === '@') {
      if (sawDot) {
        fracPart += ch;
      } else {
        intPart += ch;
      }
      i += 1;
      continue;
    }
    if (ch >= '1' && ch <= '9') {
      // A significant digit in the skeleton: the pattern's own value is the rounding increment.
      if (sawDot) {
        fracPart += ch;
      } else {
        intPart += ch;
      }
      i += 1;
      continue;
    }
    if (ch === ',') {
      if (sawDot) {
        throw new PatternError('grouping separator in the fraction part');
      }
      groupPositions.push(intPart.length);
      i += 1;
      continue;
    }
    if (ch === '.') {
      if (sawDot) {
        throw new PatternError('more than one decimal separator');
      }
      sawDot = true;
      i += 1;
      continue;
    }
    break;
  }
  if (intPart === '' && fracPart === '') {
    throw new PatternError('pattern has no digit placeholders');
  }
  checkGrouping(groupPositions, intPart.length);
  checkDigitOrder(intPart, fracPart);

  let scientific = false;
  let minExponentDigits = 0;
  let explicitExponentSign = false;
  if (src.charAt(i) === 'E') {
    if (groupPositions.length > 0) {
      // `#,##0E0` reads as entirely sensible and is not: scientific notation has no integer run to
      // group, so ICU refuses the combination rather than silently ignoring one half of it.
      throw new PatternError('a grouping separator cannot be combined with scientific notation');
    }
    scientific = true;
    i += 1;
    if (src.charAt(i) === '+') {
      explicitExponentSign = true;
      i += 1;
    }
    while (src.charAt(i) === '0') {
      minExponentDigits += 1;
      i += 1;
    }
    if (minExponentDigits === 0) {
      throw new PatternError('`E` must be followed by at least one `0`');
    }
  }

  const skeleton = intPart + fracPart;
  const sigCount = countOf(skeleton, '@');
  let minSig = 0;
  let maxSig = 0;
  if (sigCount > 0) {
    if (skeleton.includes('0')) {
      throw new PatternError(
        'significant-digit (`@`) and fraction-digit (`0`) forms cannot be mixed'
      );
    }
    minSig = sigCount;
    // `@@##` — the `#`s AFTER the run of `@`s widen the maximum.
    const firstAt = skeleton.indexOf('@');
    const lastAt = skeleton.lastIndexOf('@');
    if (skeleton.slice(firstAt, lastAt).includes('#')) {
      throw new PatternError('`#` may not appear between `@` placeholders');
    }
    maxSig = minSig + countOf(skeleton.slice(lastAt + 1), '#');
  }

  // The rounding increment is the skeleton's own numeric value when it carries a non-zero digit.
  let roundingIncrement: string | null = null;
  if (/[1-9]/.test(skeleton)) {
    const intText = intPart.replace(/[#@]/g, '');
    const fracText = fracPart.replace(/[#@]/g, '');
    const asNumber = `${intText === '' ? '0' : intText}.${fracText}`;
    if (/[1-9]/.test(asNumber)) {
      roundingIncrement = asNumber;
    }
  }

  // Grouping: the last `,` gives the primary size, the one before it the secondary.
  let groupingSize = 0;
  let secondaryGroupingSize = 0;
  if (groupPositions.length > 0) {
    const last = groupPositions[groupPositions.length - 1] ?? 0;
    groupingSize = intPart.length - last;
    if (groupPositions.length > 1) {
      const prev = groupPositions[groupPositions.length - 2] ?? 0;
      secondaryGroupingSize = last - prev;
    }
  }
  if (groupingSize === 0) {
    secondaryGroupingSize = 0;
  }

  return {
    minInt: countOf(intPart, '0') + countOf(intPart, /[1-9]/),
    maxInt: intPart.length,
    alwaysShowDecimal: sawDot && fracPart === '',
    minFrac: countOf(fracPart, '0') + countOf(fracPart, /[1-9]/),
    maxFrac: fracPart.replace(/[@]/g, '').length,
    minSig,
    maxSig,
    roundingIncrement,
    groupingSize,
    secondaryGroupingSize,
    scientific,
    minExponentDigits,
    explicitExponentSign,
    next: i,
  };
}

/**
 * ICU's separator rules, which a typo reaches easily and which both parsers used to wave through.
 *
 * A TRAILING comma (`#,##0,`) silently turned grouping OFF — the exact opposite of what the pattern
 * reads as — and a doubled comma (`#,,##0`) asked for a group of width zero. A LEADING comma is
 * legal and means grouping by one (`,0` renders `1,2,3,5`), which is why this checks positions
 * rather than rejecting anything unusual-looking.
 */
function checkGrouping(positions: readonly number[], intLength: number): void {
  for (let i = 0; i < positions.length; i += 1) {
    const at = positions[i] ?? 0;
    if (i > 0 && at === (positions[i - 1] ?? 0)) {
      throw new PatternError('two adjacent grouping separators (a group of width zero)');
    }
    if (at === intLength) {
      // No integer place follows this separator. `,0` is fine (grouping by one) because a digit
      // does follow; `,.0` and `0,.0` are not, and the `intLength > 0` guard this replaces let the
      // empty-integer form through.
      throw new PatternError('a trailing grouping separator');
    }
  }
}

/**
 * ICU's digit ordering: optional places sit OUTSIDE required ones.
 *
 * `#` may only precede `0` in the integer part and only follow it in the fraction part, because a
 * place that is optional inside a run of required ones has no meaning. `#,##0#` reads as a wider
 * integer part and renders `123,4568` — the separator in the wrong place, from a pattern no author
 * would diagnose. Significant-digit skeletons take no literal digits at all.
 */
function checkDigitOrder(intPart: string, fracPart: string): void {
  const skeleton = intPart + fracPart;
  if (fracPart.includes('@')) {
    // Significant digits are a count, not a position, so they have no meaning after the point.
    // `@@.#` is legal — the `@` run is in the integer part — but `0.@` is not.
    throw new PatternError('`@` cannot appear after the decimal separator');
  }
  if (skeleton.includes('@') && /[0-9]/.test(skeleton)) {
    throw new PatternError('significant-digit (`@`) and digit (`0`) forms cannot be combined');
  }
  let required = false;
  for (const ch of intPart) {
    if (ch === '0' || (ch >= '1' && ch <= '9')) {
      required = true;
    } else if (ch === '#' && required) {
      throw new PatternError('`#` cannot follow `0` before the decimal separator');
    }
  }
  let optional = false;
  for (const ch of fracPart) {
    if (ch === '#') {
      optional = true;
    } else if ((ch === '0' || (ch >= '1' && ch <= '9')) && optional) {
      throw new PatternError('`0` cannot follow `#` after the decimal separator');
    }
  }
}

function countOf(text: string, what: string | RegExp): number {
  let n = 0;
  for (const ch of text) {
    if (typeof what === 'string' ? ch === what : what.test(ch)) {
      n += 1;
    }
  }
  return n;
}

/** The pattern's width for `*` padding: its length with the pad specifier (`*` + filler) removed. */
function formatWidthOf(subpattern: string): number {
  let width = 0;
  let i = 0;
  let quoted = false;
  while (i < subpattern.length) {
    const ch = subpattern.charAt(i);
    if (ch === "'" && subpattern.charAt(i + 1) === "'") {
      width += 1;
      i += 2;
      continue;
    }
    if (ch === "'") {
      quoted = !quoted;
      i += 1;
      continue;
    }
    if (!quoted && ch === '*') {
      i += 2; // the specifier and its filler contribute nothing
      continue;
    }
    width += 1;
    i += 1;
  }
  return width;
}

/** Split on an UNQUOTED `;` — a quoted one is literal text and must not divide the pattern. */
function splitSubpatterns(src: string): string[] {
  const out: string[] = [];
  let current = '';
  let quoted = false;
  let i = 0;
  while (i < src.length) {
    const ch = src.charAt(i);
    if (ch === "'" && src.charAt(i + 1) === "'") {
      current += "''";
      i += 2;
      continue;
    }
    if (ch === "'") {
      quoted = !quoted;
      current += ch;
      i += 1;
      continue;
    }
    if (ch === ';' && !quoted) {
      out.push(current);
      current = '';
      i += 1;
      continue;
    }
    current += ch;
    i += 1;
  }
  out.push(current);
  return out;
}

function parseSubpattern(src: string): {
  sub: SubPattern;
  num: NumberPart;
  pad: string | null;
  padPosition: PadPosition;
} {
  const head = readAffix(src, 0);
  const num = readNumber(src, head.next);
  const tail = readAffix(src, num.next);
  if (tail.next !== src.length) {
    throw new PatternError(`unexpected \`${src.charAt(tail.next)}\` in pattern`);
  }
  if (head.pad !== undefined && tail.pad !== undefined) {
    // One pad per subpattern, counted ACROSS the affixes. `*_#0*_` put one on each side and we
    // silently used the prefix's — the only accept/reject disagreement with the Java validator.
    throw new PatternError('at most one pad specifier per subpattern');
  }
  const pad = head.pad ?? tail.pad ?? null;
  let padPosition: PadPosition = 'beforePrefix';
  if (head.pad !== undefined) {
    // Where the `*` STOOD: leading the prefix pads the whole thing, trailing it pads between the
    // prefix and the digits.
    padPosition = head.padAfter === 0 ? 'beforePrefix' : 'afterPrefix';
  } else if (tail.pad !== undefined) {
    padPosition = tail.padAfter === 0 ? 'beforeSuffix' : 'afterSuffix';
  }
  return { sub: { prefix: head.atoms, suffix: tail.atoms }, num, pad, padPosition };
}

/** Parse an ICU decimal pattern. Throws {@link PatternError} on anything the grammar does not allow. */
export function parseNumberPattern(src: string): NumberPattern {
  if (src === '') {
    throw new PatternError('empty pattern');
  }
  if (src.length > MAX_PATTERN_LENGTH) {
    // Deliberately stricter than ICU, which has no limit: a pattern is a layout, not a document.
    // Mirrored from `FormatPattern.check` so the two parsers agree — a guard living on one side
    // only is a guard that produces a disagreement instead of a rule.
    throw new PatternError(`pattern is longer than ${String(MAX_PATTERN_LENGTH)} characters`);
  }
  const parts = splitSubpatterns(src);
  if (parts.length > 2) {
    throw new PatternError('a pattern has at most one `;`');
  }
  const positiveText = parts[0] ?? '';
  const positive = parseSubpattern(positiveText);
  const negative = parts.length === 2 ? parseSubpattern(parts[1] ?? '') : null;

  const multiplierOf = (sub: SubPattern): number => {
    for (const atom of [...sub.prefix, ...sub.suffix]) {
      if (atom.kind === 'percent') {
        return 100;
      }
      if (atom.kind === 'permille') {
        return 1000;
      }
    }
    return 1;
  };
  const hasCurrency = (sub: SubPattern): boolean =>
    [...sub.prefix, ...sub.suffix].some((a) => a.kind === 'currency');

  return {
    positive: positive.sub,
    negative: negative === null ? null : negative.sub,
    minInt: positive.num.minInt,
    maxInt: positive.num.maxInt,
    alwaysShowDecimal: positive.num.alwaysShowDecimal,
    minFrac: positive.num.minFrac,
    maxFrac: positive.num.maxFrac,
    minSig: positive.num.minSig,
    maxSig: positive.num.maxSig,
    roundingIncrement: positive.num.roundingIncrement,
    groupingSize: positive.num.groupingSize,
    secondaryGroupingSize: positive.num.secondaryGroupingSize,
    multiplier: multiplierOf(positive.sub),
    scientific: positive.num.scientific,
    minExponentDigits: positive.num.minExponentDigits,
    explicitExponentSign: positive.num.explicitExponentSign,
    padChar: positive.pad,
    padPosition: positive.padPosition,
    formatWidth: positive.pad === null ? 0 : formatWidthOf(positiveText),
    needsCurrency: hasCurrency(positive.sub) || (negative !== null && hasCurrency(negative.sub)),
  };
}

/* --------------------------------------------------------------- arithmetic */

/**
 * A decimal as digits and a power of ten: value = ±`digits` × 10^`exp`.
 *
 * `digits` holds no decimal point and no sign, so shifting is `exp += n` and rounding is a truncation
 * plus a carry — both exact at any length, which is the point. A `number` anywhere in here would
 * discard the precision the carrier is a string to preserve.
 */
interface Dec {
  neg: boolean;
  digits: string;
  exp: number;
}

/** Parse a carrier. Returns `null` for anything that is not a plain or exponent-form decimal. */
function parseDecimal(carrier: string): Dec | null {
  const text = carrier.trim();
  if (text === '') {
    return null;
  }
  let i = 0;
  let neg = false;
  const first = text.charAt(0);
  if (first === '-' || first === '+') {
    neg = first === '-';
    i = 1;
  }
  let intDigits = '';
  while (i < text.length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
    intDigits += text.charAt(i);
    i += 1;
  }
  let fracDigits = '';
  if (text.charAt(i) === '.') {
    i += 1;
    while (i < text.length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
      fracDigits += text.charAt(i);
      i += 1;
    }
  }
  if (intDigits === '' && fracDigits === '') {
    return null;
  }
  let exp = -fracDigits.length;
  if (i < text.length) {
    const marker = text.charAt(i);
    if (marker !== 'e' && marker !== 'E') {
      return null;
    }
    i += 1;
    let expNeg = false;
    const sign = text.charAt(i);
    if (sign === '-' || sign === '+') {
      expNeg = sign === '-';
      i += 1;
    }
    let expDigits = '';
    while (i < text.length && text.charAt(i) >= '0' && text.charAt(i) <= '9') {
      expDigits += text.charAt(i);
      i += 1;
    }
    if (expDigits === '' || i !== text.length || expDigits.length > 6) {
      return null; // bounded: `1e999999999999` must not reach a `'0'.repeat(n)` below
    }
    const magnitude = Number(expDigits);
    exp += expNeg ? -magnitude : magnitude;
  }
  const digits = stripLeadingZeros(intDigits + fracDigits);
  return digits === '0' ? { neg, digits: '0', exp: 0 } : { neg, digits, exp };
}

function stripLeadingZeros(digits: string): string {
  let i = 0;
  while (i < digits.length - 1 && digits.charAt(i) === '0') {
    i += 1;
  }
  return digits.slice(i);
}

function isZero(d: Dec): boolean {
  return !/[1-9]/.test(d.digits);
}

/** Add one to a digit string, growing it by a place on overflow (`999` → `1000`). */
function increment(digits: string): string {
  const out = digits.split('');
  let i = out.length - 1;
  while (i >= 0) {
    const ch = out[i] ?? '0';
    if (ch === '9') {
      out[i] = '0';
      i -= 1;
    } else {
      out[i] = String.fromCharCode(ch.charCodeAt(0) + 1);
      return out.join('');
    }
  }
  return `1${out.join('')}`;
}

/**
 * Should a truncation at `keep` digits round the kept part up?
 *
 * The nine ECMA-402 modes differ only in how they treat the discarded remainder, so they are decided
 * here in one place against two facts: whether the remainder is non-zero, and how it compares with
 * one half. Spreading that across nine call sites is how a rounding bug survives a test suite.
 */
function roundsUp(
  digits: string,
  keep: number,
  neg: boolean,
  mode: RoundingMode,
  lastKept: string
): boolean {
  const rest = digits.slice(keep);
  if (!/[1-9]/.test(rest)) {
    return false; // nothing discarded; no mode rounds up on an exact value
  }
  const head = rest.charAt(0);
  const tailNonZero = /[1-9]/.test(rest.slice(1));
  const aboveHalf = head > '5' || (head === '5' && tailNonZero);
  const exactlyHalf = head === '5' && !tailNonZero;
  switch (mode) {
    case 'expand':
      return true;
    case 'trunc':
      return false;
    case 'ceil':
      return !neg;
    case 'floor':
      return neg;
    case 'halfExpand':
      return aboveHalf || exactlyHalf;
    case 'halfTrunc':
      return aboveHalf;
    case 'halfEven':
      return aboveHalf || (exactlyHalf && (lastKept.charCodeAt(0) - 48) % 2 === 1);
    case 'halfCeil':
      return aboveHalf || (exactlyHalf && !neg);
    case 'halfFloor':
      return aboveHalf || (exactlyHalf && neg);
  }
}

/** Round `d` so that it keeps `keep` digits from the left, adjusting `exp` to match. */
function roundToLength(d: Dec, keep: number, mode: RoundingMode): Dec {
  if (keep >= d.digits.length) {
    return d;
  }
  const dropped = d.digits.length - keep;
  if (keep <= 0) {
    // Every digit sits BELOW the target place, so the whole value is the remainder — but it does not
    // begin immediately below that place. `keep` is negative by exactly the number of empty places
    // in between, and those have to be written in before the half-comparison, or a leading `5` reads
    // as one half when it is in fact a twentieth: `#,##0` on `0.05` rounds to `0.1`, which is not
    // merely the wrong number but not an integer, from an integer pattern.
    const remainder = '0'.repeat(-keep) + d.digits;
    const up = roundsUp(remainder, 0, d.neg, mode, '0');
    // One unit in the target place, which is the least significant place the pattern keeps.
    return up
      ? { neg: d.neg, digits: '1', exp: d.exp + d.digits.length - keep }
      : { neg: d.neg, digits: '0', exp: 0 };
  }
  const kept = d.digits.slice(0, keep);
  const up = roundsUp(d.digits, keep, d.neg, mode, kept.charAt(keep - 1));
  const digits = up ? increment(kept) : kept;
  // `increment` may have grown the string (`99` → `100`), and that costs nothing here: the extra
  // digit IS the carry, so `100` at the same exponent is already the right value.
  return { neg: d.neg, digits: stripLeadingZeros(digits), exp: d.exp + dropped };
}

/** Round to a fixed number of FRACTION digits — i.e. to a multiple of 10^-`frac`. */
function roundToFraction(d: Dec, frac: number, mode: RoundingMode): Dec {
  if (d.exp >= -frac) {
    return d;
  }
  const keep = d.digits.length + d.exp + frac;
  const rounded = roundToLength(d, keep, mode);
  return normaliseTo(rounded, -frac);
}

/** Round to a count of SIGNIFICANT digits — the `@` form. */
function roundToSignificant(d: Dec, sig: number, mode: RoundingMode): Dec {
  if (isZero(d)) {
    return d;
  }
  return roundToLength(d, sig, mode);
}

/** Re-express `d` with exactly the given exponent, padding digits with zeros where it can. */
function normaliseTo(d: Dec, exp: number): Dec {
  if (isZero(d)) {
    return { neg: d.neg, digits: '0', exp };
  }
  if (d.exp === exp) {
    return d;
  }
  if (d.exp > exp) {
    const grow = d.exp - exp;
    if (grow > 1000) {
      return d; // bounded; a pattern cannot ask for a thousand places
    }
    return { neg: d.neg, digits: d.digits + '0'.repeat(grow), exp };
  }
  return d;
}

/** Divide a digit string by a small positive integer, returning quotient digits and the remainder. */
function divSmall(digits: string, divisor: number): { quotient: string; remainder: number } {
  let remainder = 0;
  let quotient = '';
  for (const ch of digits) {
    const current = remainder * 10 + (ch.charCodeAt(0) - 48);
    quotient += String(Math.floor(current / divisor));
    remainder = current % divisor;
  }
  return { quotient: stripLeadingZeros(quotient), remainder };
}

/** Multiply a digit string by a small positive integer. */
function mulSmall(digits: string, factor: number): string {
  let carry = 0;
  let out = '';
  for (let i = digits.length - 1; i >= 0; i -= 1) {
    const product = (digits.charCodeAt(i) - 48) * factor + carry;
    out = String(product % 10) + out;
    carry = Math.floor(product / 10);
  }
  while (carry > 0) {
    out = String(carry % 10) + out;
    carry = Math.floor(carry / 10);
  }
  return stripLeadingZeros(out === '' ? '0' : out);
}

/**
 * Round to the nearest multiple of a rounding increment (`#,##0.05`).
 *
 * Both value and increment are shifted until the increment is a whole number, so the whole thing is
 * integer division on digit strings — no float, and no dependence on the increment being a power of
 * ten (`0.05` and `0.25` are the interesting cases and neither is).
 */
function roundToIncrement(d: Dec, incrementText: string, mode: RoundingMode): Dec {
  const inc = parseDecimal(incrementText);
  if (inc === null || isZero(inc)) {
    return d;
  }
  const scale = Math.min(d.exp, inc.exp);
  const value = normaliseTo(d, scale);
  const unit = normaliseTo(inc, scale);
  const unitValue = Number(unit.digits);
  if (!Number.isSafeInteger(unitValue) || unitValue <= 0) {
    return d;
  }
  const { quotient, remainder } = divSmall(value.digits, unitValue);
  if (remainder === 0) {
    return value;
  }
  // Compare twice the remainder with the divisor to place it against the half-way point, then reuse
  // the one rounding decision by expressing that comparison as a synthetic remainder digit string.
  const twice = remainder * 2;
  const marker = twice > unitValue ? '9' : twice === unitValue ? '5' : '1';
  const up = roundsUp(
    `${quotient}${marker}`,
    quotient.length,
    value.neg,
    mode,
    quotient.charAt(quotient.length - 1)
  );
  const steps = up ? increment(quotient) : quotient;
  return { neg: value.neg, digits: mulSmall(steps, unitValue), exp: scale };
}

/* ---------------------------------------------------------------- rendering */

/** The locale's symbols, read from `Intl` rather than assumed (ADR-0034 §3 step 6). */
interface LocaleSymbols {
  group: string;
  decimal: string;
  minus: string;
  plus: string;
  percent: string;
  permille: string;
  exponential: string;
  /** The locale's zero digit — ASCII digits are offset onto it, which is how Devanagari and Arabic-Indic work. */
  zero: string;
}

const SYMBOL_CACHE = new Map<string, LocaleSymbols>();

function symbolsFor(locale: string): LocaleSymbols {
  const cached = SYMBOL_CACHE.get(locale);
  if (cached !== undefined) {
    return cached;
  }
  const found: Record<string, string> = {};
  for (const part of new Intl.NumberFormat(locale, {
    useGrouping: true,
    minimumFractionDigits: 1,
    signDisplay: 'always',
  }).formatToParts(-12345.6)) {
    found[part.type] ??= part.value;
  }
  for (const part of new Intl.NumberFormat(locale, { signDisplay: 'always' }).formatToParts(1)) {
    if (part.type === 'plusSign') {
      found['plusSign'] = part.value;
    }
  }
  const zero = new Intl.NumberFormat(locale, { useGrouping: false }).format(0);
  const symbols: LocaleSymbols = {
    group: found['group'] ?? ',',
    decimal: found['decimal'] ?? '.',
    minus: found['minusSign'] ?? '-',
    plus: found['plusSign'] ?? '+',
    percent:
      new Intl.NumberFormat(locale, { style: 'percent' })
        .formatToParts(1)
        .find((p) => p.type === 'percentSign')?.value ?? '%',
    permille: '‰',
    exponential: 'E',
    zero: zero === '' ? '0' : zero,
  };
  SYMBOL_CACHE.set(locale, symbols);
  return symbols;
}

const CURRENCY_CACHE = new Map<string, string>();

/**
 * What this locale shows for this currency, spacing included.
 *
 * Asked of `Intl` rather than assembled, because the answer is not just a symbol: ICU inserts a
 * non-breaking space between an ISO code and the digits in some locales, and it is locale data which
 * ones. `¤¤#,##0.00` under `en-US` is `USD` + U+00A0 + `1,234.57`, and a hand-built
 * visibly wrong.
 */
function currencyAffix(locale: string, code: string, wide: boolean): string {
  const key = `${locale}|${code}|${String(wide)}`;
  const cached = CURRENCY_CACHE.get(key);
  if (cached !== undefined) {
    return cached;
  }
  let text = code;
  try {
    const symbol = new Intl.NumberFormat(locale, {
      style: 'currency',
      currency: code,
      currencyDisplay: wide ? 'code' : 'symbol',
    })
      .formatToParts(1)
      .find((part) => part.type === 'currency')?.value;
    if (symbol !== undefined) {
      text = symbol;
    }
  } catch {
    text = code; // an unknown code is a publish error; a renderer still has to render something
  }
  CURRENCY_CACHE.set(key, text);
  return text;
}

/**
 * ICU's currency spacing: a NON-BREAKING space sits between the currency and the digits when the
 * currency reads as a word rather than as a mark.
 *
 * `¤¤#,##0.00` is `USD\u00a01,234.57` and `¤#,##0.00` is `$1,234.57` — both measured. The difference
 * is whether the currency text is alphabetic, not which pattern was written, and it applies on
 * whichever side of the digits the pattern puts it (`#,##0.00¤¤` is `1,234.57\u00a0USD`).
 */
const CURRENCY_SPACE = '\u00a0';

function needsCurrencySpacing(text: string, side: 'prefix' | 'suffix'): boolean {
  const adjacent = side === 'prefix' ? text.slice(-1) : text.slice(0, 1);
  return /\p{L}/u.test(adjacent);
}

function renderAffix(
  atoms: readonly AffixAtom[],
  symbols: LocaleSymbols,
  locale: string,
  currency: string | undefined,
  side: 'prefix' | 'suffix'
): string {
  let out = '';
  for (let i = 0; i < atoms.length; i += 1) {
    const atom = atoms[i];
    if (atom === undefined) {
      continue;
    }
    switch (atom.kind) {
      case 'literal':
        out += atom.text;
        break;
      case 'currency': {
        if (currency === undefined) {
          break;
        }
        const text = currencyAffix(locale, currency, atom.wide);
        // Adjacent to the digits means last in a prefix, or first in a suffix.
        const adjacent = side === 'prefix' ? i === atoms.length - 1 : i === 0;
        out +=
          adjacent && needsCurrencySpacing(text, side)
            ? side === 'prefix'
              ? text + CURRENCY_SPACE
              : CURRENCY_SPACE + text
            : text;
        break;
      }
      case 'percent':
        out += symbols.percent;
        break;
      case 'permille':
        out += symbols.permille;
        break;
      case 'minus':
        out += symbols.minus;
        break;
      case 'plus':
        out += symbols.plus;
        break;
    }
  }
  return out;
}

/** Map ASCII digits onto the locale's own, by offset from its zero. */
function localiseDigits(ascii: string, zero: string): string {
  if (zero === '0') {
    return ascii;
  }
  const base = zero.codePointAt(0) ?? 48;
  let out = '';
  for (const ch of ascii) {
    out += ch >= '0' && ch <= '9' ? String.fromCodePoint(base + (ch.charCodeAt(0) - 48)) : ch;
  }
  return out;
}

/**
 * Split the integer digits into groups, right to left, honouring a secondary size when the pattern
 * gave one (`#,##,##0` is 3 then 2s).
 *
 * Returns the GROUPS rather than a joined string on purpose: the separator is locale data and is not
 * known here, and joining with a placeholder first would mean picking a character that can never
 * occur in the output — a bet that fails quietly in the locales whose group separator is itself a
 * space.
 */
function group(intDigits: string, primary: number, secondary: number): string[] {
  if (primary <= 0 || intDigits.length <= primary) {
    return [intDigits];
  }
  const head = intDigits.slice(0, intDigits.length - primary);
  const groups: string[] = [intDigits.slice(intDigits.length - primary)];
  const size = secondary > 0 ? secondary : primary;
  let rest = head;
  while (rest.length > size) {
    groups.unshift(rest.slice(rest.length - size));
    rest = rest.slice(0, rest.length - size);
  }
  groups.unshift(rest);
  return groups;
}

/** Options a pattern cannot carry — ADR-0034 §2's object form. */
export interface PatternFormatOptions {
  readonly locale?: string;
  readonly roundingMode?: RoundingMode;
  readonly currency?: string;
}

/**
 * Render a decimal carrier through a parsed pattern — ADR-0034 §3's nine steps, in order.
 *
 * The order is load-bearing at four points: strategy before rounding, exponent before grouping,
 * symbols after grouping, and pad-to-width after the affixes. Reordering any of them produces a
 * different and wrong answer, which is why the steps are numbered here and in the ADR.
 */
export function formatWithPattern(
  pattern: NumberPattern,
  carrier: string,
  options: PatternFormatOptions = {}
): string {
  const parsed = parseDecimal(carrier);
  if (parsed === null) {
    return carrier; // not a number we recognise — shown as it came (ADR-0034 §3)
  }
  // A carrier whose expansion cannot fit is shown AS IT CAME rather than truncated. `1e1001` from
  // the wire would otherwise be laid out with a bounded run of zeros and render a number a thousand
  // times too small — silently, and looking entirely plausible. Refusing to expand is a rendering
  // decision; rendering the wrong number is not (ADR-0034 §3).
  if (Math.abs(parsed.exp) + parsed.digits.length > MAX_LAID_OUT_DIGITS) {
    return carrier;
  }
  const locale = options.locale ?? resolveLocale();
  const mode = options.roundingMode ?? 'halfExpand';
  const symbols = symbolsFor(locale);

  // 1. Rescale, by moving the point — never by multiplying.
  let value: Dec = parsed;
  if (pattern.multiplier !== 1) {
    value = { ...value, exp: value.exp + (pattern.multiplier === 100 ? 2 : 3) };
  }

  // 2. Split off the exponent, if the pattern asks for one. Everything below acts on the mantissa.
  let exponent = 0;
  if (pattern.scientific && !isZero(value)) {
    const magnitude = value.digits.length + value.exp - 1;
    if (pattern.maxInt > pattern.minInt) {
      // ENGINEERING notation: more integer PLACES than required digits means the exponent is a
      // multiple of the place count and the mantissa takes up the slack. `##0.###E0` on 12345 is
      // `12.35E3`, not `1.235E4`.
      exponent = Math.floor(magnitude / pattern.maxInt) * pattern.maxInt;
    } else {
      exponent = magnitude - (Math.max(1, pattern.minInt) - 1);
    }
    value = { ...value, exp: value.exp - exponent };
  }

  // 3. Round, by the strategy the pattern selected (step 0 of the ADR's list, decided at parse).
  if (pattern.roundingIncrement !== null) {
    value = roundToIncrement(value, pattern.roundingIncrement, mode);
  } else if (pattern.maxSig > 0) {
    value = roundToSignificant(value, pattern.maxSig, mode);
  } else if (pattern.scientific) {
    // Under `E` the mantissa is rounded to a count of SIGNIFICANT digits — minimum integer plus
    // maximum fraction — and the maximum integer places do not enter into it. That is ICU's rule,
    // and it is why `##0.###E0` on 12345 keeps four digits (`12.35`) rather than six.
    value = roundToSignificant(value, Math.max(1, pattern.minInt) + pattern.maxFrac, mode);
  } else {
    value = roundToFraction(value, pattern.maxFrac, mode);
  }

  // 3a. A carry can push the mantissa past its integer-digit budget — `0.###E0` on `9.9999` rounds
  // to `10.000`, which is the right VALUE and the wrong FORM: scientific notation asks for one
  // integer digit, so the carry belongs in the exponent. `1E1`, not `10E0`. It can only ever be a
  // carry of all-nines, so the shifted mantissa is `1` followed by zeros and needs no re-rounding.
  if (pattern.scientific && !isZero(value)) {
    const places = pattern.maxInt > pattern.minInt ? pattern.maxInt : Math.max(1, pattern.minInt);
    const overshoot = value.digits.length + value.exp - places;
    if (overshoot > 0) {
      exponent += overshoot;
      value = { ...value, exp: value.exp - overshoot };
    }
  }

  // 4. Pad to the minimum integer and fraction digits.
  const { intText, fracText } = layOut(value, pattern);

  // 5. Group the integer part, by the PATTERN's sizes.
  const groups = group(intText, pattern.groupingSize, pattern.secondaryGroupingSize);

  // 6. Substitute the locale's symbols and digits.
  let body =
    groups.map((g) => localiseDigits(g, symbols.zero)).join(symbols.group) +
    (fracText === ''
      ? // `0.` is a pattern that ends in a bare separator, and ICU shows it: `1.`, not `1`.
        pattern.alwaysShowDecimal
        ? symbols.decimal
        : ''
      : symbols.decimal + localiseDigits(fracText, symbols.zero));
  if (pattern.scientific) {
    const expDigits = String(Math.abs(exponent)).padStart(pattern.minExponentDigits, '0');
    const sign = exponent < 0 ? symbols.minus : pattern.explicitExponentSign ? symbols.plus : '';
    body += symbols.exponential + sign + localiseDigits(expDigits, symbols.zero);
  }

  // 7. Affix the ACTIVE subpattern — a declared negative half replaces the pair outright, sign and all.
  const useNegative = value.neg && pattern.negative !== null;
  const sub = useNegative ? pattern.negative : pattern.positive;
  const prefix = renderAffix(sub.prefix, symbols, locale, options.currency, 'prefix');
  const suffix = renderAffix(sub.suffix, symbols, locale, options.currency, 'suffix');
  const impliedMinus = value.neg && pattern.negative === null ? symbols.minus : '';
  let out = impliedMinus + prefix + body + suffix;

  // 8. Pad to the output width — the only step that measures the finished string.
  if (pattern.padChar !== null && out.length < pattern.formatWidth) {
    const filler = pattern.padChar.repeat(pattern.formatWidth - out.length);
    switch (pattern.padPosition) {
      case 'beforePrefix':
        out = filler + out;
        break;
      case 'afterPrefix':
        out = impliedMinus + prefix + filler + body + suffix;
        break;
      case 'beforeSuffix':
        out = impliedMinus + prefix + body + filler + suffix;
        break;
      case 'afterSuffix':
        out += filler;
        break;
    }
  }
  return out;
}

/** The integer and fraction digit runs, padded to the pattern's minimums. */
function layOut(value: Dec, pattern: NumberPattern): { intText: string; fracText: string } {
  let digits = value.digits;
  let exp = value.exp;
  // Significant-digit mode pads out to its minimum with zeros on the right of the value.
  if (pattern.minSig > 0 && !isZero(value) && digits.length < pattern.minSig) {
    const grow = pattern.minSig - digits.length;
    digits += '0'.repeat(grow);
    exp -= grow;
  }
  let intText: string;
  let fracText: string;
  if (exp >= 0) {
    intText = isZero(value) ? '0' : digits + '0'.repeat(Math.min(exp, MAX_LAID_OUT_DIGITS));
    fracText = '';
  } else {
    const cut = digits.length + exp;
    if (cut > 0) {
      intText = digits.slice(0, cut);
      fracText = digits.slice(cut);
    } else {
      intText = '0';
      fracText = '0'.repeat(-cut) + digits;
    }
  }
  if (isZero(value)) {
    intText = '0';
    fracText = fracText.replace(/[^0]/g, '0');
  }
  // At least one integer digit, always. `#` in the integer place widens the maximum, it does not
  // authorise an empty integer part: ICU renders `#.##` on `0.5` as `0.5`, not `.5` (measured).
  intText = intText.padStart(Math.max(pattern.minInt, 1), '0');

  if (pattern.minSig > 0) {
    // Significant-digit mode counts PLACES, not fraction digits, so `minFrac` says nothing here.
    // A zero shows its minimum anyway — `@@@` renders 0 as `0.00` — and a trailing zero is only
    // droppable while enough significant digits survive without it: `@@@` on 0.00099999 is
    // `0.00100`, where both trailing zeros are significant, while `@@##` on 9.9999 is `10`.
    if (isZero(value)) {
      return { intText: '0', fracText: '0'.repeat(Math.max(pattern.minSig - 1, 0)) };
    }
    while (fracText.endsWith('0') && significantCount(intText, fracText) > pattern.minSig) {
      fracText = fracText.slice(0, -1);
    }
    return { intText, fracText };
  }

  if (fracText.length < pattern.minFrac) {
    fracText += '0'.repeat(pattern.minFrac - fracText.length);
  }
  // Trailing optional places are dropped; required ones were just padded in.
  while (fracText.length > pattern.minFrac && fracText.endsWith('0')) {
    fracText = fracText.slice(0, -1);
  }
  return { intText, fracText };
}

/** How many digits of `intText.fracText` are significant — i.e. sit at or below the leading non-zero. */
function significantCount(intText: string, fracText: string): number {
  const all = intText + fracText;
  let leading = 0;
  while (leading < all.length && all.charAt(leading) === '0') {
    leading += 1;
  }
  return all.length - leading;
}

/** The viewer's locale, resolved once. */
let cachedLocale: string | null = null;
function resolveLocale(): string {
  cachedLocale ??= new Intl.NumberFormat().resolvedOptions().locale;
  return cachedLocale;
}
