/** The KPI tile's model (features/kpi-tile.md T1–T6, #278). Locale `en-US` throughout, for exact text. */
import { slotRow, type SlotRow } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import {
  DASH,
  changeOf,
  formatValue,
  kpiOptions,
  kpiPaint,
  sparkPoints,
  trendOf,
  type KpiOptions,
} from './kpi-model.js';

const L = 'en-US';
const opts = (over: Record<string, unknown> = {}): KpiOptions => kpiOptions(over);

/** A row whose slots read the given fields, as the shell builds it (`slotRow` over a field map). */
const row = (fields: Record<string, unknown>, key = 'k'): SlotRow =>
  slotRow({ key, fields } as Parameters<typeof slotRow>[0], {
    value: 'value',
    reference: 'reference',
    time: 'time',
  });

const shown = (value: unknown, decimals?: number): string | undefined =>
  formatValue(row({ value }), decimals, L)?.text;

describe('kpi options (guarded)', () => {
  it('defaults every option and drops an out-of-range one', () => {
    expect(opts()).toEqual({
      label: '',
      prefix: '',
      suffix: '',
      decimals: undefined,
      change: 'percent',
      goodDirection: 'up',
      trend: true,
      trendPoints: 60,
    });
    expect(opts({ decimals: 11, trendPoints: 241, change: 'delta', trend: 'yes' })).toMatchObject({
      decimals: undefined,
      trendPoints: 60,
      change: 'percent',
      trend: true,
    });
  });
});

describe('T1/T2: which row, and the value', () => {
  it('no row is the empty tile', () => {
    expect(kpiPaint([], false, opts(), L)).toMatchObject({ empty: true });
  });

  it('shows the FIRST row of the window', () => {
    expect(kpiPaint([row({ value: 2 }, 'b'), row({ value: 1 }, 'a')], false, opts(), L).value).toBe(
      '2'
    );
  });

  it('an absent or non-finite value is a dash, with no change line', () => {
    for (const value of [undefined, Number.NaN, Number.POSITIVE_INFINITY, 'abc', true]) {
      const paint = kpiPaint([row({ value, reference: 1 })], false, opts(), L);
      expect(paint.value).toBe(DASH);
      expect(paint.change).toBeUndefined();
    }
  });
});

describe('T6: the number format', () => {
  it('a plain decimal keeps its own digits, exactly, beyond a double', () => {
    expect(shown('12345678901234567890.123456789')).toBe('12,345,678,901,234,567,890.123456789');
  });

  it("a decimal's own digits are capped at 20, rounded half-expand", () => {
    expect(shown('0.123456789012345678905')).toBe('0.12345678901234567891');
    expect(shown('-0.123456789012345678905')).toBe('-0.12345678901234567891');
  });

  it('decimals fixes the digits, for a decimal and a float', () => {
    expect(shown('1.005', 2)).toBe('1.01'); // exact: a double would round this down
    expect(shown(2.5, 0)).toBe('3');
    expect(shown(1234.5, 2)).toBe('1,234.50');
  });

  it('a 64-character decimal is exact; a 65-character one goes through num()', () => {
    const d64 = `0.${'1'.repeat(62)}`;
    const d65 = `0.${'1'.repeat(63)}`;
    expect(d64).toHaveLength(64);
    expect(shown(d64)).toBe(`0.${'1'.repeat(20)}`);
    expect(shown(d65)).toBe('0.111111'); // the float rule: up to 6 digits
  });

  it('only -digits[.digits] is a plain decimal: every other form goes through num()', () => {
    expect(shown('1.')).toBe('1');
    expect(shown('.5')).toBe('0.5');
    expect(shown('-')).toBeUndefined(); // not displayable: the tile shows the dash
    expect(shown('+1.25')).toBe('1.25');
    expect(shown(' 1.5')).toBe('1.5');
    expect(shown('1.2.3')).toBeUndefined();
  });

  it('an exponent-form decimal goes through num(), never a 301-digit format', () => {
    expect(shown('1.5e-300')).toBe('0');
    expect(shown('1.5e3')).toBe('1,500');
  });

  it('an integer shows no digits, a float up to 6', () => {
    expect(shown(42)).toBe('42');
    expect(shown(0.1 + 0.2)).toBe('0.3');
    expect(shown(1 / 3)).toBe('0.333333');
  });

  it('negative zero, and a negative that rounds to zero, show no minus', () => {
    expect(shown(-0)).toBe('0');
    expect(shown('-0.00')).toBe('0.00');
    expect(shown(-0.001, 2)).toBe('0.00');
    expect(shown('-0.001', 2)).toBe('0.00');
  });
});

describe('T3/T4: the change', () => {
  const change = (fields: Record<string, unknown>, over: Record<string, unknown> = {}) => {
    const r = row(fields);
    const o = opts(over);
    const s = formatValue(r, o.decimals, L);
    return s === undefined ? undefined : changeOf(r, s, o, L);
  };

  it('percent by default, absolute, both, none', () => {
    expect(change({ value: 110, reference: 100 })).toEqual({
      text: '+10.00%',
      direction: 'up',
      tone: 'good',
    });
    expect(change({ value: 90, reference: 100 }, { change: 'absolute' })?.text).toBe('-10');
    expect(change({ value: 110.5, reference: 100 }, { change: 'both' })?.text).toBe(
      '+10.5 (+10.50%)'
    );
    expect(change({ value: 110, reference: 100 }, { change: 'none' })).toBeUndefined();
  });

  it('a percent against a negative reference uses its magnitude', () => {
    expect(change({ value: -90, reference: -100 })?.text).toBe('+10.00%');
  });

  it('a zero reference has no percent: percent shows nothing, both shows the absolute', () => {
    expect(change({ value: 5, reference: 0 })).toBeUndefined();
    expect(change({ value: 5, reference: 0 }, { change: 'both' })?.text).toBe('+5');
  });

  it('an overflowing change is no change, and a subnormal reference has no percent', () => {
    expect(change({ value: 1.797e308, reference: -1.797e308 }, { change: 'both' })).toBeUndefined();
    expect(change({ value: 1, reference: 5e-324 })).toBeUndefined();
    expect(change({ value: 1, reference: 5e-324 }, { change: 'both' })?.text).toBe('+1');
  });

  it('no reference, or a non-finite one, is no change', () => {
    expect(change({ value: 5 })).toBeUndefined();
    expect(change({ value: 5, reference: Number.NaN })).toBeUndefined();
  });

  it('the direction is decided after rounding: a change that rounds to zero is zero, neutral', () => {
    expect(change({ value: 1.0004, reference: 1 }, { change: 'absolute', decimals: 2 })).toEqual({
      text: '0.00',
      direction: 'zero',
      tone: 'neutral',
    });
    expect(change({ value: 100.000001, reference: 100 })).toEqual({
      text: '0.00%',
      direction: 'zero',
      tone: 'neutral',
    });
  });

  it('goodDirection: down flips the tone, none is neutral', () => {
    expect(change({ value: 110, reference: 100 }, { goodDirection: 'down' })?.tone).toBe('bad');
    expect(change({ value: 90, reference: 100 }, { goodDirection: 'down' })?.tone).toBe('good');
    expect(change({ value: 90, reference: 100 }, { goodDirection: 'none' })?.tone).toBe('neutral');
  });

  it('the absolute change follows the value digits when decimals is unset, capped at 6', () => {
    expect(change({ value: '10.125', reference: 10 }, { change: 'absolute' })?.text).toBe('+0.125');
    expect(change({ value: '10.12345678', reference: 10 }, { change: 'absolute' })?.text).toBe(
      '+0.123457'
    );
  });
});

describe('T5: the trend', () => {
  const rows = (values: unknown[]): SlotRow[] =>
    values.map((value, i) => row({ value }, `r${String(i)}`));

  it('is the window, newest first in, oldest first out', () => {
    expect(trendOf(rows([3, 2, 1]), true, opts())).toEqual([1, 2, 3]);
  });

  it('only with time bound and trend on', () => {
    expect(trendOf(rows([3, 2, 1]), false, opts())).toEqual([]);
    expect(trendOf(rows([3, 2, 1]), true, opts({ trend: false }))).toEqual([]);
  });

  it('skips non-finite values, caps at trendPoints, needs two points', () => {
    expect(trendOf(rows([3, Number.NaN, 'x', 2, 1]), true, opts({ trendPoints: 2 }))).toEqual([
      2, 3,
    ]);
    expect(trendOf(rows([3]), true, opts())).toEqual([]);
  });

  it('draws evenly spaced points scaled to their own range; a flat run is level', () => {
    expect(sparkPoints([1, 3, 2])).toBe('0.00,100.00 50.00,0.00 100.00,50.00');
    expect(sparkPoints([5, 5])).toBe('0.00,50.00 100.00,50.00');
    expect(sparkPoints([5])).toBe('');
  });
});
