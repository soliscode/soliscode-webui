/**
 * The TS half of the shared number-pattern vectors (ADR-0034 §6).
 *
 * `metadata/vectors/format/decimal.json` is rendered by BOTH this test and, where `oracle` is true,
 * by ICU4J in the Java `FormatVectorTest`. Its expectations were generated from ICU4J rather than
 * written by hand, so this suite measures our engine against the reference implementation rather than
 * against our own reading of the spec — which is the whole argument for adopting a specified grammar
 * instead of inventing one.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import {
  PatternError,
  formatWithPattern,
  parseNumberPattern,
  type RoundingMode,
} from './decimal-pattern';

interface VectorCase {
  name: string;
  pattern: string;
  value: string;
  locale: string;
  roundingMode?: string;
  currency?: string;
  expect: string;
  oracle: boolean;
}

interface VectorFile {
  description: string;
  cases: VectorCase[];
}

interface RejectCase {
  name: string;
  pattern: string;
  icuRejects: boolean;
  stricterThanIcu?: string;
}

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/format'
);

const VECTORS = JSON.parse(readFileSync(join(VECTOR_DIR, 'decimal.json'), 'utf8')) as VectorFile;

const REJECTS = JSON.parse(readFileSync(join(VECTOR_DIR, 'decimal-rejects.json'), 'utf8')) as {
  description: string;
  cases: RejectCase[];
};

describe('number-pattern vectors', () => {
  it('loaded a non-empty corpus', () => {
    // A vector file that silently fails to load looks exactly like a vector file that passes.
    expect(VECTORS.cases.length).toBeGreaterThan(40);
  });

  it.each(VECTORS.cases.map((c) => [c.name, c] as const))('%s', (_name, testCase) => {
    const pattern = parseNumberPattern(testCase.pattern);
    const rendered = formatWithPattern(pattern, testCase.value, {
      locale: testCase.locale,
      ...(testCase.roundingMode === undefined
        ? {}
        : { roundingMode: testCase.roundingMode as RoundingMode }),
      ...(testCase.currency === undefined ? {} : { currency: testCase.currency }),
    });
    expect(rendered).toBe(testCase.expect);
  });

  it('covers every construct ADR-0034 §2 lists', () => {
    // A grammar feature with no vector is a feature with no oracle. This walks the constructs rather
    // than counting cases, because a corpus can grow while leaving a whole feature unexercised.
    const patterns = VECTORS.cases.map((c) => c.pattern);
    const constructs: Record<string, (p: string) => boolean> = {
      'fraction digits': (p) => p.includes('0.0'),
      'optional digits': (p) => p.includes('#.#'),
      grouping: (p) => p.includes(',#'),
      'secondary grouping': (p) => /,#+,/.test(p),
      'negative subpattern': (p) => p.includes(';'),
      'explicit sign': (p) => p.startsWith('+'),
      'quoted literal': (p) => p.includes("'"),
      percent: (p) => p.includes('%') && !p.includes("'%'"),
      'per-mille': (p) => p.includes('‰'),
      currency: (p) => p.includes('¤'),
      'wide currency': (p) => p.includes('¤¤'),
      'rounding increment': (p) => /\.\d*[1-9]/.test(p),
      scientific: (p) => p.includes('E'),
      'significant digits': (p) => p.includes('@'),
      padding: (p) => p.includes('*'),
      'zero padding': (p) => /^0+$/.test(p),
    };
    const missing = Object.entries(constructs)
      .filter(([, matches]) => !patterns.some(matches))
      .map(([name]) => name);
    expect(missing).toEqual([]);
  });

  it('marks exactly the cases ICU cannot check as oracle:false', () => {
    // The exception must stay an exception. If a later edit marks a row `oracle: false` to make it
    // pass, this catches it: only the two rounding modes with no java.math.RoundingMode qualify.
    const excluded = VECTORS.cases.filter((c) => !c.oracle);
    expect(excluded.map((c) => c.roundingMode).sort()).toEqual(['halfCeil', 'halfFloor']);
  });
});

describe('number-pattern rejections', () => {
  // The same corpus the Java `FormatPatternRejectTest` runs. A pattern the server refuses and the
  // client renders — or the reverse — is precisely the two-gate drift this design exists to avoid,
  // so the two parsers are held to one list rather than to two readings of the same paragraph.
  it('loaded the rejection corpus', () => {
    expect(REJECTS.cases.length).toBeGreaterThanOrEqual(12);
    expect(REJECTS.cases.some((c) => c.icuRejects)).toBe(true);
    expect(REJECTS.cases.some((c) => !c.icuRejects)).toBe(true);
  });

  it.each(REJECTS.cases.map((c) => [c.name, c] as const))('rejects: %s', (_name, testCase) => {
    expect(() => parseNumberPattern(testCase.pattern)).toThrow(PatternError);
  });
});

describe('bounds, where refusing beats answering', () => {
  // ADR-0034 §3: a carrier too extreme to lay out is shown AS IT CAME. The alternative is not
  // "no output" but a WRONG output — a bounded run of zeros renders a number orders of magnitude
  // too small, silently, and looking entirely plausible in a cell.
  it('shows an unlayoutable carrier unchanged rather than truncating it', () => {
    const pattern = parseNumberPattern('#,##0');
    expect(formatWithPattern(pattern, '1e1001', { locale: 'en-US' })).toBe('1e1001');
    expect(formatWithPattern(pattern, '1e-1001', { locale: 'en-US' })).toBe('1e-1001');
  });

  it('still lays out a number just inside the bound', () => {
    const pattern = parseNumberPattern('0');
    const rendered = formatWithPattern(pattern, '1e900', { locale: 'en-US' });
    expect(rendered).toHaveLength(901);
    expect(rendered.startsWith('1')).toBe(true);
  });

  it('refuses an exponent too long to parse at all', () => {
    // `parseDecimal` bounds the exponent's DIGIT COUNT before anything allocates, so
    // `1e999999999999` cannot reach a `repeat()`. It is a carrier a wire can legitimately carry.
    expect(formatWithPattern(parseNumberPattern('0'), '1e999999999999', { locale: 'en-US' })).toBe(
      '1e999999999999'
    );
  });
});
