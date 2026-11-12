import { describe, expect, it } from 'vitest';

import { binHistogram, finiteOf } from './chart-histogram.js';

describe('binHistogram (histogram.md T29, #280)', () => {
  it('counts into equal-width bins over a fixed range; the last bin is closed', () => {
    const out = binHistogram([0, 1, 4.99, 5, 9.99, 10], { bins: 2, min: 0, max: 10 }, 'en-US');
    expect(out.counts).toEqual([3, 3]);
    expect(out.notCounted).toBe(0);
    expect(out.intervals).toEqual(['[0, 5)', '[5, 10]']);
  });

  it('does not count a value outside a fixed range, never clamping it into an edge bar', () => {
    const out = binHistogram([-1, 5, 11], { bins: 2, min: 0, max: 10 }, 'en-US');
    expect(out.counts).toEqual([0, 1]);
    expect(out.notCounted).toBe(2);
  });

  it('never counts a missing, null or non-finite value as 0', () => {
    const out = binHistogram(
      [undefined, null, Number.NaN, Infinity, 'x', '', true, 3],
      { bins: 1 },
      'en-US'
    );
    expect(out.counts).toEqual([1]);
    expect(out.notCounted).toBe(7);
  });

  it('reads a decimal that arrives as a numeric string', () => {
    expect(finiteOf('12.5')).toBe(12.5);
    expect(binHistogram(['1.5', '2.5'], { bins: 2 }, 'en-US').counts).toEqual([1, 1]);
  });

  it('bins over the data extent without a fixed range', () => {
    const out = binHistogram([10, 20, 30, 40], { bins: 3 }, 'en-US');
    expect(out.counts).toEqual([1, 1, 2]);
    expect(out.notCounted).toBe(0);
  });

  it('gives one honest bar when every value is equal, not a division by zero', () => {
    const out = binHistogram([7, 7, 7], { bins: 1 }, 'en-US');
    expect(out.counts).toEqual([3]);
    expect(out.intervals).toEqual(['[6.5, 7.5]']);
  });

  it('counts nothing when the extent is too wide to bin, instead of dividing by infinity', () => {
    const out = binHistogram([-1e308, 1e308], { bins: 4 }, 'en-US');
    expect(out.counts).toEqual([]);
    expect(out.notCounted).toBe(2);
  });

  it('is empty for an empty window', () => {
    expect(binHistogram([], { bins: 5 }, 'en-US')).toEqual({
      labels: [],
      intervals: [],
      counts: [],
      notCounted: 0,
    });
  });

  it('labels adjacent edges distinctly, even where fixed compact precision would collide', () => {
    const out = binHistogram([1200, 1280], { bins: 2, min: 1200, max: 1280 }, 'en-US');
    expect(out.labels[0]).not.toBe(out.labels[1]);
    expect(out.labels).toEqual(['1.2K', '1.24K']);
  });

  it('keeps a value just below max out of a phantom extra bin (floating-point rounding)', () => {
    const out = binHistogram([0.3 - Number.EPSILON], { bins: 3, min: 0, max: 0.3 }, 'en-US');
    expect(out.counts.reduce((a, b) => a + b, 0)).toBe(1);
    expect(out.counts).toHaveLength(3);
  });
});
