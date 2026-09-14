/**
 * Value formatting by column TYPE (ADR-0034 §1, #182 slice 1).
 *
 * The defect these pin is not a wrong format — it is a column whose type the metadata DECLARES being
 * rendered as though it had none. So most of these assert what a column shows with no metadata
 * written at all, which is the half an app author never thinks to test.
 */
import { describe, expect, it } from 'vitest';

import { COLUMN_TYPE, expandDecimal, resolveFormatter, type ColumnFormat } from './value-format.js';

/** A fixed instant, asserted through the SAME local-zone arithmetic the formatter uses (§5). */
const INSTANT_MS = Date.UTC(2026, 8, 10, 17, 43, 40);
const INSTANT_MICROS = INSTANT_MS * 1000;
const localExpected = (): string => {
  const d = new Date(INSTANT_MS);
  const pad = (n: number): string => String(n).padStart(2, '0');
  return (
    `${String(d.getFullYear())}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}` +
    ` ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
  );
};

describe('type defaults', () => {
  it('renders a TIMESTAMP as a date-time — the reported defect, with no format declared', () => {
    // #182 as filed: `startTime` showed `1757520220197000`. The carrier is epoch MICROseconds.
    const f = resolveFormatter(COLUMN_TYPE.timestamp);
    expect(f.text(INSTANT_MICROS)).toBe(localExpected());
    expect(f.text(INSTANT_MICROS)).not.toContain(String(INSTANT_MICROS));
  });

  it('keeps the epoch as `raw`, which is what an external system quotes', () => {
    const f = resolveFormatter(COLUMN_TYPE.timestamp);
    expect(f.raw(INSTANT_MICROS)).toBe(String(INSTANT_MICROS));
  });

  it('bounds a FLOAT64 by FRACTION digits, not significant digits', () => {
    // A significant-digit bound would render `123456.789` as `123457`, destroying the integer part to
    // suppress noise in the fractional one. Both halves asserted, since the wrong rule passes the first.
    const f = resolveFormatter(COLUMN_TYPE.float64);
    expect(f.text(12.437500000000002)).toBe('12.4375');
    expect(f.text(123456.789)).toBe('123456.789');
    expect(f.text(2)).toBe('2'); // trailing zeros trimmed, and no bare '2.'
  });

  it('leaves a DECIMAL carrier alone — every digit, no rounding, no padding, no grouping', () => {
    // The carrier is a string precisely so precision survives a value JS cannot represent. The type
    // default must not be the place it is lost.
    const f = resolveFormatter(COLUMN_TYPE.decimal);
    expect(f.text('0.1234567890123456789')).toBe('0.1234567890123456789');
    expect(f.text('187.42')).toBe('187.42');
    expect(f.text('1000000')).toBe('1000000'); // ungrouped: the default is locale-neutral
  });

  it('EXPANDS a decimal out of exponent form, at the default as much as under a format', () => {
    // `BigDecimal.toString()` emits scientific notation at some scales, so a server that never
    // intended it can send `1E+10` — as unreadable in a price column as an epoch in a date column.
    const f = resolveFormatter(COLUMN_TYPE.decimal);
    expect(f.text('1E+10')).toBe('10000000000');
    // …and `raw` keeps it verbatim: the two together match a user searching either way, which is the
    // one case where they deliberately differ.
    expect(f.raw('1E+10')).toBe('1E+10');
  });

  it('renders BYTES as a placeholder and declares itself OPAQUE', () => {
    // Every cell renders identically, so a search for `…` would match every row and anything else
    // none. `opaque` is how search knows to skip the column rather than to match nothing usefully.
    const f = resolveFormatter(COLUMN_TYPE.bytes);
    expect(f.text(new Uint8Array([1, 2]))).toBe('…');
    expect(f.raw(new Uint8Array([1, 2]))).toBe('');
    expect(f.opaque).toBe(true);
  });

  it('leaves strings, enums, ints and bools as they are', () => {
    expect(resolveFormatter(COLUMN_TYPE.string).text('AAPL')).toBe('AAPL');
    expect(resolveFormatter(COLUMN_TYPE.enum).text('RUNNING')).toBe('RUNNING');
    expect(resolveFormatter(COLUMN_TYPE.int64).text(4821)).toBe('4821'); // no grouping by default
    expect(resolveFormatter(COLUMN_TYPE.bool).text(true)).toBe('true');
  });

  it('floors a NEGATIVE timestamp rather than truncating toward the epoch', () => {
    // `new Date(-0.5)` truncates toward zero, so an instant 1µs before the epoch would render as the
    // epoch itself — a second in the wrong direction, on exactly the values nobody has test data for.
    const f = resolveFormatter(COLUMN_TYPE.timestamp);
    const justBefore = f.text(-1); // 1µs before the epoch
    const epoch = f.text(0);
    expect(justBefore).not.toBe(epoch);
    expect(new Date(justBefore.replace(' ', 'T')).getTime()).toBeLessThan(
      new Date(epoch.replace(' ', 'T')).getTime()
    );
  });

  it('renders a very small FLOAT in exponent form rather than as a false zero', () => {
    // The six-fraction-digit rule has one deliberate escape: `(1e-7).toFixed(6)` is `0.000000`, and a
    // price that is small is not a price that is zero. Stated in the ADR because it is a rule with an
    // exception, and an exception nobody wrote down is a bug waiting to be "fixed".
    const f = resolveFormatter(COLUMN_TYPE.float64);
    expect(f.text(1e-7)).toBe('1e-7');
    expect(f.text(0)).toBe('0'); // an actual zero still reads as one
  });

  it('renders `undefined` as empty for every type, and never `NaN`', () => {
    // A renderer is not the place to discover a missing value, and `NaN` in a price column is worse
    // than a blank.
    for (const type of Object.values(COLUMN_TYPE)) {
      expect(resolveFormatter(type).text(undefined)).toBe('');
      expect(resolveFormatter(type).raw(undefined)).toBe('');
    }
  });

  it('falls back to the identity for an UNKNOWN type rather than dropping the value', () => {
    // A virtual table's schema is derived; a type this client does not know must still render its
    // value, because the alternative is a blank column that looks like missing data.
    expect(resolveFormatter(99).text('something')).toBe('something');
    expect(resolveFormatter(undefined).text('something')).toBe('something');
  });
});

describe('expandDecimal', () => {
  it('expands both exponent directions, and keeps the sign', () => {
    expect(expandDecimal('1E+10')).toBe('10000000000');
    expect(expandDecimal('1.5e-3')).toBe('0.0015');
    expect(expandDecimal('-2.5E+3')).toBe('-2500');
    expect(expandDecimal('1.23E+2')).toBe('123');
    expect(expandDecimal('5E-1')).toBe('0.5');
  });

  it('expands WITHOUT going through a float', () => {
    // The whole reason a decimal is carried as a string. `Number('1.2345678901234567890E+5')` has
    // already lost digits by the time it is formatted.
    expect(expandDecimal('1.2345678901234567890E+5')).toBe('123456.78901234567890');
  });

  it('leaves a malformed exponent alone rather than inventing a value', () => {
    // The hand parse replaced a regex the security lint refused; these are the cases the regex used
    // to reject by not matching, and which a hand parse can accidentally accept.
    expect(expandDecimal('1E')).toBe('1E');
    expect(expandDecimal('1E+')).toBe('1E+');
    expect(expandDecimal('E5')).toBe('E5');
    expect(expandDecimal('1.2.3E5')).toBe('1.2.3E5');
    expect(expandDecimal('1E5x')).toBe('1E5x');
    expect(expandDecimal('abcE5')).toBe('abcE5');
  });

  it('REFUSES to expand a carrier that would allocate without bound', () => {
    // `'0'.repeat(n)` throws RangeError past the maximum string length, and this function is fed
    // values straight off the wire — so `1e999999999999` would take out the cell, and with it the
    // clipboard and search paths that share the call. Bounded at the input AND at the output, since a
    // modest exponent with a long mantissa expands just as far.
    expect(() => expandDecimal('1e999999999999')).not.toThrow();
    expect(expandDecimal('1e999999999999')).toBe('1e999999999999');
    expect(expandDecimal(`1e${'9'.repeat(7)}`)).toBe(`1e${'9'.repeat(7)}`);
    expect(expandDecimal('1e5000')).toBe('1e5000'); // within the digit bound, past the length one
    // …and something genuinely long but bounded still expands, so the guard is a bound and not a ban.
    expect(expandDecimal('1e900')).toHaveLength(901);
  });

  it('keeps an explicit leading plus — "otherwise untouched" includes the sign', () => {
    expect(expandDecimal('+1e2')).toBe('+100');
    expect(expandDecimal('-1e2')).toBe('-100');
  });

  it('leaves a plain decimal, and a non-number, exactly as received', () => {
    expect(expandDecimal('187.42')).toBe('187.42');
    expect(expandDecimal('')).toBe('');
    expect(expandDecimal('not a number')).toBe('not a number');
  });
});

/**
 * A format as the INTERPRETER produces it: pattern plus the grammar already chosen.
 *
 * The renderer only ever sees resolved formats — the grammar is decided once, at interpret time,
 * from the column's declared type (ADR-0034 §6). These helpers exist so a test cannot accidentally
 * hand it a bare pattern and re-create the ambiguity the design removes.
 */
const num = (pattern: string, rest: Record<string, unknown> = {}): ColumnFormat => ({
  via: 'pattern',
  grammar: 'number',
  pattern,
  ...rest,
});
const time = (pattern: string, rest: Record<string, unknown> = {}): ColumnFormat => ({
  via: 'pattern',
  grammar: 'time',
  pattern,
  ...rest,
});
/** An `intl` format as the interpreter produces it — options already allow-listed. */
const intl = (
  options: Record<string, string | number | boolean>,
  grammar: 'number' | 'time' = 'number',
  rest: Record<string, unknown> = {}
): ColumnFormat => ({ via: 'intl', grammar, options, ...rest });

describe('a declared format (ADR-0034 §2)', () => {
  it('renders a decimal carrier through the pattern, exactly', () => {
    const formatter = resolveFormatter(COLUMN_TYPE.decimal, num('#,##0.00'));
    // The mutation that catches this is the obvious implementation, `Number(v).toFixed(2)`: the
    // double nearest this carrier is 0.12345678901234568, and rounding it to 17 places diverges.
    expect(formatter.text('0.1234567890123456789')).toBe('0.12');
    expect(formatter.text('1234.5678')).toBe('1,234.57');
  });

  it('keeps `raw` the carrier verbatim, so search still matches what an external system quotes', () => {
    const formatter = resolveFormatter(COLUMN_TYPE.decimal, num("0.0'%'"));
    expect(formatter.text('12.345')).toBe('12.3%');
    expect(formatter.raw('12.345')).toBe('12.345');
  });

  it('applies a pattern to a float64 and an int64 too', () => {
    expect(resolveFormatter(COLUMN_TYPE.float64, num("0.0'%'")).text(12.437500000000002)).toBe(
      '12.4%'
    );
    expect(resolveFormatter(COLUMN_TYPE.int64, num('#,##0')).text(12345678)).toBe('12,345,678');
  });

  it('carries the object form’s rounding mode', () => {
    const half = resolveFormatter(COLUMN_TYPE.decimal, num('#,##0', { roundingMode: 'halfEven' }));
    const away = resolveFormatter(COLUMN_TYPE.decimal, num('#,##0'));
    expect(half.text('2.5')).toBe('2');
    expect(away.text('2.5')).toBe('3'); // halfExpand is the default (ADR-0034 §2)
  });

  // The client has no publish step and can meet a document from a newer minor, or a schema that
  // changed under it. Each of these lands on the TYPE default — never on the raw carrier, which is
  // the noise this module exists to remove.
  it('degrades an unparseable pattern to the type default', () => {
    const formatter = resolveFormatter(COLUMN_TYPE.decimal, num("0.0'%"));
    expect(formatter.text('1E+10')).toBe('10000000000'); // the decimal default: expanded, ungrouped
  });

  it('degrades a number pattern on a string column to the type default', () => {
    expect(resolveFormatter(COLUMN_TYPE.string, num('#,##0.00')).text('hello')).toBe('hello');
  });

  it('degrades a VALID number pattern on a timestamp column to the date default', () => {
    // `#,##0.00` is chosen deliberately: it PARSES. A test using a date pattern here would pass
    // whether or not the type guard exists, because the date pattern fails to parse anyway — the
    // guard would be protected by a test that cannot see it. Without the guard this renders the
    // epoch micros as `1,757,520,220,197,000.00`.
    const formatter = resolveFormatter(COLUMN_TYPE.timestamp, num('#,##0.00'));
    expect(formatter.text(1757520220197000)).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
  });

  it('degrades a DATE pattern to the type default rather than reading it as literals', () => {
    // `yyyy-MM-dd` contains no digit placeholders, so a decimal parser refuses it. If it did not,
    // every cell would render the literal text `yyyy-MM-dd` — the failure mode ADR-0034's first
    // design review called Critical, reachable here by a different route.
    const formatter = resolveFormatter(COLUMN_TYPE.timestamp, num('yyyy-MM-dd'));
    expect(formatter.text(1757520220197000)).toMatch(/^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
    expect(resolveFormatter(COLUMN_TYPE.float64, time('yyyy-MM-dd')).text(1.5)).toBe('1.5');
  });

  it('degrades when the runtime type is unknown', () => {
    expect(resolveFormatter(undefined, num('#,##0.00')).text('12.5')).toBe('12.5');
  });
});

describe('the object form reaches the renderer (ADR-0034 §2)', () => {
  // The MR review found the object form was coerced to `undefined` in the interpreter, so it never
  // arrived here at all. These pin the half that lives in this module: given the spec, the formatter
  // uses it. `currency` had no test anywhere, and it is the only way to render money.
  it('renders a currency from the code, not from the viewer', () => {
    const usd = resolveFormatter(COLUMN_TYPE.decimal, num('¤#,##0.00', { currency: 'USD' }));
    expect(usd.text('1234.5678')).toBe('$1,234.57');
    // A different code through the SAME pattern — proving the code is read, not the pattern's shape.
    const jpy = resolveFormatter(COLUMN_TYPE.decimal, num('¤#,##0.00', { currency: 'JPY' }));
    expect(jpy.text('1234.5678')).toBe('¥1,234.57');
  });

  it('renders a quoted currency sign as text, needing no code', () => {
    expect(resolveFormatter(COLUMN_TYPE.decimal, num("0.0'¤'")).text('12.345')).toBe('12.3¤');
  });

  it('degrades a currency pattern with no code rather than inventing one', () => {
    // Publish rejects this, but the client has no publish step and can meet the document anyway.
    // The type default is the answer, never a currency guessed from the viewer's locale.
    expect(resolveFormatter(COLUMN_TYPE.decimal, num('¤#,##0.00')).text('1234.5678')).toBe(
      '1234.5678'
    );
  });
});

describe('the `intl` escape hatch (ADR-0034 §2)', () => {
  it('renders magnitude-adaptive output a pattern cannot express', () => {
    const compact = resolveFormatter(COLUMN_TYPE.int64, intl({ notation: 'compact' }));
    expect(compact.text(1234567)).toBe('1.2M');
    const long = resolveFormatter(
      COLUMN_TYPE.int64,
      intl({ notation: 'compact', compactDisplay: 'long' })
    );
    expect(long.text(1234567)).toBe('1.2 million');
  });

  it('keeps a DECIMAL carrier exact through `Intl`', () => {
    // The same property §3 relies on for the pattern path: the carrier string reaches `Intl`
    // unparsed. The mutation that catches this is the obvious `Number(carrier)`, whose nearest
    // double to this value differs in the last digits.
    const formatter = resolveFormatter(
      COLUMN_TYPE.decimal,
      intl({ minimumFractionDigits: 19, maximumFractionDigits: 19, useGrouping: false })
    );
    expect(formatter.text('0.1234567890123456789')).toBe('0.1234567890123456789');
  });

  it('applies our own prefix, suffix and scale around it', () => {
    const bp = resolveFormatter(
      COLUMN_TYPE.float64,
      intl({ minimumFractionDigits: 2, maximumFractionDigits: 2 }, 'number', {
        scale: 0.01,
        suffix: '%',
      })
    );
    expect(bp.text(250)).toBe('2.50%'); // 250 basis points
  });

  it('renders a LOCALE-ORDERED date, which is what a pattern is the wrong shape for', () => {
    const formatter = resolveFormatter(
      COLUMN_TYPE.timestamp,
      intl({ dateStyle: 'medium', timeZone: 'UTC' }, 'time')
    );
    // The field ORDER belongs to the locale here — that is the whole point of asking for a style
    // rather than writing `yyyy-MM-dd`, which fixes the order in every locale.
    expect(formatter.text(1757520220197231)).toBe('Sep 10, 2025');
  });

  it('keeps `raw` the carrier, so quick search still matches what a ticket quotes', () => {
    const formatter = resolveFormatter(COLUMN_TYPE.int64, intl({ notation: 'compact' }));
    expect(formatter.text(1234567)).toBe('1.2M');
    expect(formatter.raw(1234567)).toBe('1234567');
  });

  it('degrades to the type default when the runtime type is the other family', () => {
    const formatter = resolveFormatter(COLUMN_TYPE.string, intl({ notation: 'compact' }));
    expect(formatter.text('hello')).toBe('hello');
  });
});

describe('`scale` never reaches a decimal carrier (ADR-0034 §3/§6)', () => {
  // Publish and the interpreter both refuse `scale` on a decimal column — but only where they KNOW
  // the type. On a VIRTUAL-backed column neither does: the derived schema belongs to reconcile, so
  // publish sees no type and the interpreter sees none either. The runtime type is the last thing
  // that can tell, and refusing here is the compatibility fallback doing its job.
  it('degrades rather than sending the carrier through `Number()`', () => {
    const scaled = resolveFormatter(COLUMN_TYPE.decimal, {
      via: 'intl',
      grammar: 'number',
      options: { maximumFractionDigits: 20, useGrouping: false },
      scale: 1,
    });
    // The type DEFAULT — the carrier's digits untouched — not a float's nearest approximation.
    expect(scaled.text('0.1234567890123456789')).toBe('0.1234567890123456789');
  });

  it('still applies `scale` where the carrier is a number', () => {
    const scaled = resolveFormatter(COLUMN_TYPE.float64, {
      via: 'intl',
      grammar: 'number',
      options: { minimumFractionDigits: 2, maximumFractionDigits: 2 },
      scale: 0.01,
    });
    expect(scaled.text(250)).toBe('2.50');
  });
});
