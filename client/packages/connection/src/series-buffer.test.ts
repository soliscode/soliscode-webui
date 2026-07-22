import { describe, expect, it } from 'vitest';

import { SeriesBuffer, lttb, type SeriesPoint } from './series-buffer.js';

const pts = (...ys: number[]): SeriesPoint[] => ys.map((y, x) => ({ x, y }));

describe('lttb', () => {
  it('returns the input unchanged when it already fits or threshold < 3', () => {
    const data = pts(1, 2, 3, 4);
    expect(lttb(data, 4)).toEqual(data);
    expect(lttb(data, 10)).toEqual(data);
    expect(lttb(data, 2)).toEqual(data); // degenerate threshold → no downsample
  });

  it('downsamples to exactly `threshold` points, keeping first and last', () => {
    const data = pts(0, 5, 1, 6, 2, 7, 3, 8, 4, 9); // 10 points
    const out = lttb(data, 5);
    expect(out).toHaveLength(5);
    expect(out[0]).toEqual({ x: 0, y: 0 });
    expect(out[out.length - 1]).toEqual({ x: 9, y: 9 });
  });

  it('preserves a sharp spike (the visually significant extreme survives)', () => {
    // A flat line with one tall spike at x=50; downsampling must keep the spike.
    const data: SeriesPoint[] = Array.from({ length: 101 }, (_, x) => ({
      x,
      y: x === 50 ? 1000 : 0,
    }));
    const out = lttb(data, 20);
    expect(out.some((p) => p.y === 1000)).toBe(true);
  });
});

describe('SeriesBuffer — append (time series)', () => {
  it('retains points in x-order and caps raw at historyDepth', () => {
    const buf = new SeriesBuffer({ historyDepth: 100 });
    for (let x = 0; x < 500; x++) {
      buf.push(x, x * 2);
    }
    expect(buf.rawLength).toBeLessThanOrEqual(100);
    const data = buf.renderData();
    // Newest point retained; oldest dropped (ring).
    expect(data[data.length - 1]).toEqual({ x: 499, y: 998 });
    expect(data[0]?.x).toBeGreaterThanOrEqual(400);
    // Strictly ascending, unique x.
    const xs = data.map((p) => p.x);
    expect(xs).toEqual([...xs].sort((a, b) => a - b));
    expect(new Set(xs).size).toBe(xs.length);
  });

  it('replaces the last point on a SAME x (last-writer-wins) without adding a duplicate', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(1, 10);
    buf.push(2, 20);
    buf.push(2, 25); // same x → replace the value in place
    expect(buf.renderData()).toEqual([
      { x: 1, y: 10 },
      { x: 2, y: 25 },
    ]);
  });

  it('IGNORES an older x rather than overwriting the newest point (#80), and counts the drop', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(1, 10);
    buf.push(2, 20);
    buf.push(1, 99); // OLDER x → out of contract for a monotonic series → dropped, not applied
    // The newest point (x:2) survives intact, the axis does not regress, and no duplicate x appears —
    // the old behavior produced [{x:1,y:10},{x:1,y:99}], destroying the latest value.
    expect(buf.renderData()).toEqual([
      { x: 1, y: 10 },
      { x: 2, y: 20 },
    ]);
    expect(buf.outOfOrderDrops).toBe(1);
  });

  it('does not mark the buffer dirty when an older point is ignored (nothing changed)', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(1, 10);
    buf.push(2, 20);
    buf.renderData(); // clears the dirty flag
    expect(buf.dirty).toBe(false);
    buf.push(1, 99); // ignored → no state change → stays clean
    expect(buf.dirty).toBe(false);
    expect(buf.outOfOrderDrops).toBe(1);
  });

  it('downsamples to the budget when raw exceeds it (LTTB)', () => {
    const buf = new SeriesBuffer({ historyDepth: 10_000, maxPoints: 50 });
    for (let x = 0; x < 4000; x++) {
      buf.push(x, Math.sin(x / 20));
    }
    expect(buf.renderData().length).toBeLessThanOrEqual(50);
  });

  it('clips render output to the zoom range without touching raw retention', () => {
    const buf = new SeriesBuffer({ historyDepth: 1000 });
    for (let x = 0; x < 200; x++) {
      buf.push(x, x);
    }
    buf.setWindow(1000, { min: 50, max: 60 });
    const data = buf.renderData();
    expect(data.every((p) => p.x >= 50 && p.x <= 60)).toBe(true);
    expect(buf.rawLength).toBe(200); // raw unaffected by the window
  });

  it('pushMany appends a batch of points', () => {
    const buf = new SeriesBuffer({ historyDepth: 100 });
    buf.pushMany([
      { x: 1, y: 10 },
      { x: 2, y: 20 },
      { x: 3, y: 30 },
    ]);
    expect(buf.rawLength).toBe(3);
    expect(buf.renderData()).toEqual([
      { x: 1, y: 10 },
      { x: 2, y: 20 },
      { x: 3, y: 30 },
    ]);
  });
});

describe('SeriesBuffer — update (keyed/category)', () => {
  it('replaces the value for an existing key and returns all points (no LTTB)', () => {
    const buf = new SeriesBuffer({ historyDepth: 10, mode: 'update' });
    buf.push(1, 100);
    buf.push(2, 200);
    buf.push(1, 150); // update key 1
    expect(buf.renderData()).toEqual([
      { x: 1, y: 150 },
      { x: 2, y: 200 },
    ]);
  });

  it('caps distinct keys at historyDepth, dropping the oldest', () => {
    const buf = new SeriesBuffer({ historyDepth: 3, mode: 'update' });
    for (let x = 0; x < 6; x++) {
      buf.push(x, x);
    }
    expect(buf.rawLength).toBe(3);
    expect(buf.renderData().map((p) => p.x)).toEqual([3, 4, 5]);
  });
});

describe('SeriesBuffer — dirty flag', () => {
  it('is set on push/clear/setWindow and cleared by renderData', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    expect(buf.dirty).toBe(true); // fresh buffer renders once
    buf.renderData();
    expect(buf.dirty).toBe(false);
    buf.push(1, 1);
    expect(buf.dirty).toBe(true);
    buf.renderData();
    buf.setWindow(800);
    expect(buf.dirty).toBe(true);
    buf.renderData();
    buf.clear();
    expect(buf.dirty).toBe(true);
  });
});
