import { describe, expect, it } from 'vitest';

import {
  buildHeatmapMatrix,
  canonicalDecimal,
  compareCanonical,
  type MatrixSpec,
} from './chart-heatmap.js';

const SPEC: MatrixSpec = { x: 'x', y: 'y', value: 'v' };
const row = (fields: Record<string, unknown>): { fields: Record<string, unknown> } => ({ fields });

describe('buildHeatmapMatrix (heatmap.md T31, #126)', () => {
  it('draws one cell per row at its category indices, categories ascending', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 2, y: 'b', v: 5 }), row({ x: 1, y: 'a', v: 3 }), row({ x: 2, y: 'a', v: 4 })],
      SPEC,
      'en-US'
    );
    expect(out.xLabels).toEqual(['1', '2']);
    expect(out.yLabels).toEqual(['a', 'b']);
    expect(out.cells.map((c) => c.value)).toEqual([
      [1, 1, 5, 5],
      [0, 0, 3, 3],
      [1, 0, 4, 4],
    ]);
    expect(out.cells[0]?.name).toBe('2 · b: 5');
    expect(out.notDrawn).toBe(0);
    expect([out.lo, out.hi]).toEqual([3, 5]);
  });

  it('orders text categories with a numeric collator, numbers before text', () => {
    const rows = ['cpu10', 'total', 'cpu2', 'cpu0'].map((y) => row({ x: 1, y, v: 1 }));
    rows.push(row({ x: 1, y: 7, v: 1 }));
    expect(buildHeatmapMatrix(rows, SPEC, 'en-US').yLabels).toEqual([
      '7',
      'cpu0',
      'cpu2',
      'cpu10',
      'total',
    ]);
  });

  it('keeps the FIRST row on a shared cell and counts the later ones as not drawn', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 1, y: 'a', v: 10 }), row({ x: 1, y: 'a', v: 20 }), row({ x: 1, y: 'a', v: 30 })],
      SPEC
    );
    expect(out.cells).toHaveLength(1);
    expect(out.cells[0]?.value[3]).toBe(10);
    expect(out.notDrawn).toBe(2);
  });

  it('never draws a missing coordinate or a missing, null or non-finite value (never as 0)', () => {
    const out = buildHeatmapMatrix(
      [
        row({ y: 'a', v: 1 }),
        row({ x: 1, y: null, v: 1 }),
        row({ x: 1, y: 'a' }),
        row({ x: 1, y: 'a', v: null }),
        row({ x: 1, y: 'a', v: Number.NaN }),
        row({ x: 1, y: 'a', v: Infinity }),
        row({ x: 1, y: 'a', v: '' }),
        row({ x: 1, y: new Uint8Array([1]), v: 1 }),
        row({ x: 1, y: 'a', v: '2.5' }),
      ],
      SPEC
    );
    expect(out.cells.map((c) => c.value[3])).toEqual([2.5]);
    expect(out.notDrawn).toBe(8);
  });

  it('labels an empty-string category as (blank)', () => {
    const out = buildHeatmapMatrix([row({ x: '', y: 'a', v: 1 })], SPEC, 'en-US');
    expect(out.xLabels).toEqual(['(blank)']);
  });

  it('on a decimal axis, orders numerically and merges by EXACT value, first spelling labels it', () => {
    const out = buildHeatmapMatrix(
      ['-3', '1.10', '-5', '1.9', '1.0', '1.00', '1e0', '0.1', '0.10000000000000000001'].map((x) =>
        row({ x, y: 'a', v: 1 })
      ),
      { ...SPEC, xKind: 'decimal' },
      'en-US'
    );
    // 1.0 / 1.00 / 1e0 are one value; 0.1 and 0.10000000000000000001 are equal as doubles, not as decimals.
    expect(out.xLabels).toEqual([
      '-5',
      '-3',
      '0.1',
      '0.10000000000000000001',
      '1.0',
      '1.10',
      '1.9',
    ]);
    expect(out.notDrawn).toBe(2);
  });

  it('on a decimal axis, is exact beyond the double range: no overflow to text, exact order', () => {
    const out = buildHeatmapMatrix(
      ['1e400', '-1e400', '10e399', '1e-400', '0', '0.1', '-5'].map((x) =>
        row({ x, y: 'a', v: 1 })
      ),
      { ...SPEC, xKind: 'decimal' },
      'en-US'
    );
    // 1e400 and 10e399 are one value; -1e400 sorts first, 1e-400 between 0 and 0.1.
    expect(out.xLabels).toEqual(['-1e400', '-5', '0', '1e-400', '0.1', '1e400']);
    expect(out.notDrawn).toBe(1);
  });

  it('on a string axis, keeps numeric-looking values distinct ("007" vs "7", ids beyond 2^53)', () => {
    const ids = ['007', '7', '0x10', '16', '12345678901234567890', '12345678901234567891'];
    const out = buildHeatmapMatrix(
      ids.map((x) => row({ x, y: 'a', v: 1 })),
      SPEC,
      'en-US'
    );
    expect(out.xLabels).toHaveLength(ids.length);
    expect(out.notDrawn).toBe(0);
  });

  it('canonicalises decimals exactly', () => {
    expect(canonicalDecimal('1.00')).toBe(canonicalDecimal('1'));
    expect(canonicalDecimal('-0.0')).toBe('0');
    expect(canonicalDecimal('0010.50')).toBe(canonicalDecimal('1.05e1'));
    expect(canonicalDecimal('0.1')).not.toBe(canonicalDecimal('0.10000000000000000001'));
    expect(canonicalDecimal('abc')).toBeUndefined();
    expect(canonicalDecimal('.')).toBeUndefined();
    expect(canonicalDecimal('1e')).toBeUndefined();
    expect(canonicalDecimal('1.2.3')).toBeUndefined();
    expect(canonicalDecimal('--1')).toBeUndefined();
    expect(canonicalDecimal('1e+21')).toBe(canonicalDecimal(String(1e21)));
    expect(canonicalDecimal('+2E-3')).toBe(canonicalDecimal('0.002'));
    expect(canonicalDecimal('1'.repeat(100_000) + 'x')).toBeUndefined();
  });

  it('canonicalises a long VALID decimal with inner zeros in linear time (review: /0+$/ was quadratic)', () => {
    // 200k inner zeros reach the zero-stripping; the old regex took ~13 s at 100k.
    const zeros = '0'.repeat(200_000);
    const started = performance.now();
    expect(canonicalDecimal(`1${zeros}1`)).toBe(`1${zeros}1e0`);
    expect(canonicalDecimal(`1.${zeros}1`)).toBe(`1${zeros}1e-200001`);
    expect(canonicalDecimal(`${zeros}1${zeros}`)).toBe('1e200000');
    expect(performance.now() - started).toBeLessThan(1000);
  });

  it('compares canonical decimals by exact value, signs and magnitudes included', () => {
    const c = (a: string, b: string): number =>
      compareCanonical(canonicalDecimal(a) ?? '', canonicalDecimal(b) ?? '');
    expect(c('0.1', '0.10000000000000000001')).toBeLessThan(0);
    expect(c('-0.1', '-0.10000000000000000001')).toBeGreaterThan(0);
    expect(c('-1e-400', '1e-400')).toBeLessThan(0);
    expect(c('0', '-0.0')).toBe(0);
    expect(c('100', '99.999999999999999999')).toBeGreaterThan(0);
    expect(c('1.5', '1.50')).toBe(0);
  });

  it('draws nothing for a NaN or infinite category', () => {
    const out = buildHeatmapMatrix(
      [
        row({ x: Number.NaN, y: 'a', v: 1 }),
        row({ x: 1, y: Infinity, v: 1 }),
        row({ x: -Infinity, y: 'a', v: 1 }),
        row({ x: 2, y: 'a', v: 1 }),
      ],
      SPEC
    );
    expect(out.xLabels).toEqual(['2']);
    expect(out.notDrawn).toBe(3);
  });

  it('lets only a drawable row claim a cell: a later valid row on the pair is drawn', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 1, y: 'a', v: null }), row({ x: 1, y: 'a', v: 4 })],
      SPEC
    );
    expect(out.cells.map((c) => c.value[3])).toEqual([4]);
    expect(out.notDrawn).toBe(1);
  });

  it('keeps an empty string and a literal "(blank)" as two categories', () => {
    const out = buildHeatmapMatrix(
      [row({ x: '', y: 'a', v: 1 }), row({ x: '(blank)', y: 'a', v: 2 })],
      SPEC,
      'en-US'
    );
    expect(out.cells).toHaveLength(2);
    expect(out.notDrawn).toBe(0);
  });

  it('doubles a $ in the cell name, so the {b} template cannot read it as a pattern', () => {
    const out = buildHeatmapMatrix([row({ x: '$&', y: 'a', v: 1 })], SPEC, 'en-US');
    expect(out.cells[0]?.name).toBe('$$& · a: 1');
    // What ECharts' String.replace substitution then shows.
    expect('{b}'.replace('{b}', out.cells[0]?.name ?? '')).toBe('$& · a: 1');
  });

  it('labels the colour key with the unhalved scale', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 1, y: 'a', v: -1e308 }), row({ x: 2, y: 'a', v: 1e308 })],
      SPEC
    );
    expect(out.scaleLabels).toEqual(['1e+308', '-1e+308']);
  });

  it('cannot forge a pair with a separator inside a label', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 'a · b', y: 'c', v: 1 }), row({ x: 'a', y: 'b · c', v: 2 })],
      SPEC
    );
    expect(out.cells).toHaveLength(2);
    expect(out.notDrawn).toBe(0);
  });

  it('labels a timestamp category as a time of day, ordered by time, distinct by value', () => {
    const t0 = Date.UTC(2026, 0, 1, 12, 0, 0) * 1000;
    const out = buildHeatmapMatrix(
      [
        row({ x: t0 + 1_000_000, y: 'a', v: 1 }),
        row({ x: t0, y: 'a', v: 1 }),
        // Half a second later: the same label, still its own column.
        row({ x: t0 + 500_000, y: 'a', v: 1 }),
      ],
      { ...SPEC, xKind: 'timestamp' },
      'en-US'
    );
    expect(out.xLabels).toHaveLength(3);
    expect(out.xLabels[0]).toBe(out.xLabels[1]);
    expect(out.xLabels[2]).not.toBe(out.xLabels[0]);
    expect(out.xLabels[0]).toMatch(/\d{2}:\d{2}:\d{2}/);
    expect(out.cells.map((c) => c.value[0])).toEqual([2, 0, 1]);
  });

  it('adds the date to timestamp labels once the categories span more than one local day', () => {
    const t0 = new Date(2026, 0, 1, 0, 0, 0).getTime() * 1000;
    const day = 86_400_000_000;
    const oneDay = buildHeatmapMatrix(
      [row({ x: t0, y: 'a', v: 1 })],
      { ...SPEC, xKind: 'timestamp' },
      'en-US'
    );
    const days = buildHeatmapMatrix(
      [row({ x: t0, y: 'a', v: 1 }), row({ x: t0 + day, y: 'a', v: 1 })],
      { ...SPEC, xKind: 'timestamp' },
      'en-US'
    );
    expect(oneDay.xLabels[0]).not.toMatch(/2026/);
    expect(days.xLabels).toHaveLength(2);
    expect(days.xLabels[0]).toMatch(/2026/);
    expect(days.xLabels[0]).not.toBe(days.xLabels[1]);
  });

  it('draws a value outside a fixed scale at the edge colour, keeping the raw value', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 1, y: 'a', v: 100.4 }), row({ x: 2, y: 'a', v: -3 }), row({ x: 3, y: 'a', v: 50 })],
      { ...SPEC, min: 0, max: 100 }
    );
    expect(out.cells.map((c) => [c.value[2], c.value[3]])).toEqual([
      [100, 100.4],
      [0, -3],
      [50, 50],
    ]);
    expect(out.notDrawn).toBe(0);
    expect([out.lo, out.hi]).toEqual([0, 100]);
  });

  it('gives a flat extent one honest colour, and an empty matrix a usable scale', () => {
    expect(buildHeatmapMatrix([row({ x: 1, y: 'a', v: 7 })], SPEC)).toMatchObject({
      lo: 6.5,
      hi: 7.5,
    });
    expect(buildHeatmapMatrix([], SPEC)).toMatchObject({ lo: 0, hi: 1, cells: [] });
    // Beyond 2^52 a ±0.5 pad rounds away; the pad grows with the value.
    const big = buildHeatmapMatrix([row({ x: 1, y: 'a', v: 2 ** 60 })], SPEC);
    expect(big.hi).toBeGreaterThan(big.lo);
  });

  it('pads a flat extent at ±Number.MAX_VALUE without overflowing the scale', () => {
    for (const v of [Number.MAX_VALUE, -Number.MAX_VALUE]) {
      const out = buildHeatmapMatrix([row({ x: 1, y: 'a', v })], SPEC);
      expect(Number.isFinite(out.lo) && Number.isFinite(out.hi)).toBe(true);
      expect(out.hi).toBeGreaterThan(out.lo);
    }
  });

  it('does not draw an int64 or timestamp category beyond 2^53: it decoded lossily', () => {
    const unsafe = 2 ** 53 + 2;
    for (const kind of ['int64', 'timestamp'] as const) {
      const out = buildHeatmapMatrix(
        [row({ x: unsafe, y: 'a', v: 1 }), row({ x: 2 ** 53 - 1, y: 'a', v: 1 })],
        { ...SPEC, xKind: kind },
        'en-US'
      );
      expect(out.xLabels).toHaveLength(1);
      expect(out.notDrawn).toBe(1);
    }
    // A float64 axis keeps it: a large double is exact as itself.
    expect(buildHeatmapMatrix([row({ x: unsafe, y: 'a', v: 1 })], SPEC).cells).toHaveLength(1);
  });

  it('carries a hostile label as plain text in the name, for the tooltip template to encode', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 1, y: '<img src=x onerror=alert(1)>', v: 2 })],
      SPEC,
      'en-US'
    );
    expect(out.cells[0]?.name).toBe('1 · <img src=x onerror=alert(1)>: 2');
  });

  it('halves an extent too wide to subtract, keeping the colour order', () => {
    const out = buildHeatmapMatrix(
      [row({ x: 1, y: 'a', v: -1e308 }), row({ x: 2, y: 'a', v: 1e308 })],
      SPEC
    );
    expect(Number.isFinite(out.hi - out.lo)).toBe(true);
    expect(out.cells.map((c) => c.value[2])).toEqual([out.lo, out.hi]);
    expect(out.cells.map((c) => c.value[3])).toEqual([-1e308, 1e308]);
  });
});
