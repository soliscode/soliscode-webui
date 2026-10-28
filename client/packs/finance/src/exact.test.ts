import { describe, expect, it } from 'vitest';

import {
  add,
  compare,
  exact,
  floorOnGrid,
  key,
  step,
  subtract,
  ticksBetween,
  toText,
} from './exact.js';

const e = (v: string | number) => {
  const x = exact(v);
  if (x === undefined) throw new Error(`not exact: ${String(v)}`);
  return x;
};

describe('exact decimals', () => {
  it('reads plain decimals and float64s, refuses everything else', () => {
    expect(exact('100.10')).toEqual({ units: 10010n, scale: 2 });
    expect(exact('-0.05')).toEqual({ units: -5n, scale: 2 });
    expect(exact(10.25)).toEqual({ units: 1025n, scale: 2 });
    expect(exact('1e3')).toBeUndefined();
    expect(exact(1e21)).toBeUndefined(); // String(1e21) has an exponent
    expect(exact(Number.NaN)).toBeUndefined();
    expect(exact('')).toBeUndefined();
    expect(exact(undefined)).toBeUndefined();
    expect(exact('9'.repeat(64))).toBeDefined();
    expect(exact('9'.repeat(65))).toBeUndefined();
  });

  it('compares, adds and subtracts across scales, exactly beyond a double', () => {
    expect(compare(e('100.1'), e('100.10'))).toBe(0);
    expect(compare(e('0.30000000000000000002'), e('0.30000000000000000001'))).toBe(1);
    expect(toText(add(e('0.1'), e('0.2')))).toBe('0.3');
    expect(toText(subtract(e('100.00'), e('100.05')))).toBe('-0.05');
    expect(toText(step(e('100.00'), -3, e('0.05')))).toBe('99.85');
  });

  it('floors to the tick grid toward minus infinity, negatives included', () => {
    const zero = e('0');
    expect(toText(floorOnGrid(e('100.03'), e('0.05'), zero))).toBe('100.00');
    expect(toText(floorOnGrid(e('100.05'), e('0.05'), zero))).toBe('100.05');
    expect(toText(floorOnGrid(e('-0.01'), e('0.05'), zero))).toBe('-0.05');
    expect(toText(floorOnGrid(e('-0.05'), e('0.05'), zero))).toBe('-0.05');
    expect(toText(floorOnGrid(e('7'), e('0.25'), zero))).toBe('7.00');
    // From an origin off zero's grid, and at the grid's scale, not the price's.
    expect(toText(floorOnGrid(e('100.12'), e('0.05'), e('100.03')))).toBe('100.08');
    expect(toText(floorOnGrid(e('100.0799'), e('0.05'), e('100.03')))).toBe('100.03');
  });

  it('floors exactly beyond 2^53 ticks (no Number in the count)', () => {
    const tick = e('0.00000001');
    expect(toText(floorOnGrid(e('100000000.00000003'), tick, e('0')))).toBe('100000000.00000003');
    expect(toText(floorOnGrid(e('100000000.000000035'), tick, e('0')))).toBe('100000000.00000003');
  });

  it('counts ticks between grid prices', () => {
    expect(ticksBetween(e('100.10'), e('100.00'), e('0.05'))).toBe(2);
    expect(ticksBetween(e('99.90'), e('100.00'), e('0.05'))).toBe(-2);
  });

  it('a canonical key ignores trailing zeros', () => {
    expect(key(e('100.10'))).toBe(key(e('100.1')));
    expect(key(e('100'))).toBe(key(e('100.00')));
    expect(key(e('100.1'))).not.toBe(key(e('100.01')));
  });
});
