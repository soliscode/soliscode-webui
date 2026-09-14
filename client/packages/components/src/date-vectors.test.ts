/**
 * The TS half of the shared LDML date vectors (ADR-0034 §6).
 *
 * `metadata/vectors/format/date.json` is rendered by this suite and, where `oracle` is true, by
 * ICU4J's `SimpleDateFormat` in the Java `DateVectorTest`. The rows ICU cannot check are the
 * sub-millisecond ones — it formats a millisecond-precision `Date`, so `HH:mm:ss.SSSSSS` gives
 * `.197000` where a correct implementation reading the epoch-MICROSECOND carrier gives `.197231`.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import {
  DatePatternError,
  formatWithDatePattern,
  isUsableTimeZone,
  parseDatePattern,
} from './date-pattern.js';

interface DateCase {
  name: string;
  pattern: string;
  micros: string;
  locale: string;
  timeZone: string;
  expect: string;
  oracle: boolean;
}

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/format'
);
const VECTORS = JSON.parse(readFileSync(join(VECTOR_DIR, 'date.json'), 'utf8')) as {
  description: string;
  cases: DateCase[];
};

describe('LDML date-pattern vectors', () => {
  it('loaded a non-empty corpus', () => {
    expect(VECTORS.cases.length).toBeGreaterThan(50);
  });

  it.each(VECTORS.cases.map((c) => [c.name + ' :: ' + c.pattern, c] as const))(
    '%s',
    (_name, testCase) => {
      const parsed = parseDatePattern(testCase.pattern);
      const rendered = formatWithDatePattern(parsed, Number(testCase.micros), {
        locale: testCase.locale,
        timeZone: testCase.timeZone,
      });
      expect(rendered).toBe(testCase.expect);
    }
  );

  it('marks exactly the sub-millisecond rows as oracle:false', () => {
    // The exception must stay an exception, as it does in decimal.json: only a fraction field wider
    // than ICU's millisecond `Date` can opt out, and nothing else may hide behind the same flag.
    const excluded = VECTORS.cases.filter((c) => !c.oracle);
    expect(excluded.length).toBeGreaterThan(0);
    for (const testCase of excluded) {
      const run = /S{4,9}/.exec(testCase.pattern);
      expect(
        run,
        `${testCase.pattern} opts out of the oracle without an S run beyond 3`
      ).not.toBeNull();
    }
  });

  it('covers every field symbol the engine renders', () => {
    // A symbol with no vector is a symbol with no oracle. Walks the engine's own list rather than
    // counting cases, so a corpus can grow while leaving a whole field unexercised.
    const patterns = VECTORS.cases.map((c) => c.pattern);
    const symbols = 'GyQMdEahHKkmsSzZX'.match(/./gu) ?? [];
    const missing = symbols.filter((symbol) => !patterns.some((p) => p.includes(symbol)));
    expect(missing).toEqual([]);
  });
});

interface DateRejectCase {
  name: string;
  pattern: string;
  icuRejects: boolean;
  stricterThanIcu?: string;
}

const REJECTS = JSON.parse(readFileSync(join(VECTOR_DIR, 'date-rejects.json'), 'utf8')) as {
  description: string;
  cases: DateRejectCase[];
};

describe('LDML date-pattern rejection corpus', () => {
  // The same list the Java `DateVectorTest` runs. Two parsers, one file — a pattern the server
  // refuses and the client renders, or the reverse, is the two-gate drift this design exists to
  // avoid, and it matters more here than for decimals: ICU's SimpleDateFormat refuses almost
  // nothing, so nearly every rule in this grammar is ours alone to keep consistent.
  it('loaded the corpus', () => {
    expect(REJECTS.cases.length).toBeGreaterThanOrEqual(20);
  });

  it.each(REJECTS.cases.map((c) => [`${c.name} :: ${c.pattern}`, c] as const))(
    'rejects: %s',
    (_name, testCase) => {
      expect(() => parseDatePattern(testCase.pattern)).toThrow(DatePatternError);
    }
  );

  it('gives a reason for every case ICU would have accepted', () => {
    // Almost all of them, here. A strictness with no recorded reason is indistinguishable from a bug
    // by the next person to read it.
    for (const testCase of REJECTS.cases) {
      if (!testCase.icuRejects) {
        expect(testCase.stricterThanIcu, `${testCase.pattern} has no reason`).toBeTruthy();
      }
    }
  });
});

describe('LDML date-pattern rejections', () => {
  it('refuses a symbol it cannot render, naming it', () => {
    // Rejected, not treated as a literal: `D` would otherwise render a literal `D` in every cell,
    // which is the silent-wrong-answer shape this project keeps finding.
    expect(() => parseDatePattern('yyyy-DDD')).toThrow(DatePatternError);
    expect(() => parseDatePattern('yyyy-DDD')).toThrow(/day-of-year/);
    expect(() => parseDatePattern('w')).toThrow(/week-of-year/);
    expect(() => parseDatePattern('QQQ')).toThrow(/at most 2/);
  });

  it('refuses an all-literal pattern', () => {
    // It renders the same text for every row. ICU allows it; an author has made a mistake.
    expect(() => parseDatePattern("'hello'")).toThrow(/no date fields/);
  });

  it('refuses an unterminated quote', () => {
    expect(() => parseDatePattern("yyyy'")).toThrow(/unterminated quote/);
  });

  it('accepts a quoted pattern letter as a literal', () => {
    const parsed = parseDatePattern("yyyy'D'");
    expect(
      formatWithDatePattern(parsed, 1757520220197231, { locale: 'en-US', timeZone: 'UTC' })
    ).toBe('2025D');
  });
});

describe('a time zone the platform does not know', () => {
  // `Intl.DateTimeFormat` throws a RangeError for an unknown zone, and the formatter it throws from
  // sits on the cell, clipboard and quick-search paths — so an unusable zone must be caught where a
  // format is resolved, not discovered while painting a row.
  it('is refused at resolve time', () => {
    expect(isUsableTimeZone('UTC')).toBe(true);
    expect(isUsableTimeZone('Asia/Kolkata')).toBe(true);
    expect(isUsableTimeZone(undefined)).toBe(true);
    expect(isUsableTimeZone('Mars/Base')).toBe(false);
    expect(isUsableTimeZone('')).toBe(false);
  });

  it('renders empty rather than throwing, if one reaches the engine anyway', () => {
    const parsed = parseDatePattern('yyyy-MM-dd');
    expect(() =>
      formatWithDatePattern(parsed, 1757520220197231, { locale: 'en-US', timeZone: 'Mars/Base' })
    ).not.toThrow();
    expect(
      formatWithDatePattern(parsed, 1757520220197231, { locale: 'en-US', timeZone: 'Mars/Base' })
    ).toBe('');
  });
});
