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

  it('clips render output to the range without touching raw retention', () => {
    const buf = new SeriesBuffer({ historyDepth: 1000 });
    for (let x = 0; x < 200; x++) {
      buf.push(x, x);
    }
    // The clip moved off setWindow onto setClip (#137): a resize must not clear a chart's range.
    buf.setClip({ min: 50, max: 60 });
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

describe('SeriesBuffer — seed (history backfill, #136)', () => {
  it('installs older points underneath live ones instead of dropping them', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(300, 3); // a live point landed before the backfill came back

    buf.seed([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ]);

    // push() would have dropped both as out-of-order (they are older than the newest retained
    // point) — which is exactly what makes a backfill need its own contract.
    expect(buf.renderData()).toEqual([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
      { x: 300, y: 3 },
    ]);
    expect(buf.outOfOrderDrops).toBe(0);
  });

  it('sorts a descending harvest ascending — the server sends newest-first', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });

    buf.seed([
      { x: 300, y: 3 },
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ]);

    expect(buf.renderData().map((p) => p.x)).toEqual([100, 200, 300]);
  });

  it('keeps the LIVE value when a seeded point collides on x', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(100, 999);

    buf.seed([{ x: 100, y: 1 }]);

    // The live observation is authoritative for its instant; a history row for the same instant is
    // at best a duplicate of it.
    expect(buf.renderData()).toEqual([{ x: 100, y: 999 }]);
  });

  it('trims a seed larger than the ring from the OLD end', () => {
    const buf = new SeriesBuffer({ historyDepth: 3 });

    buf.seed([
      { x: 1, y: 1 },
      { x: 2, y: 2 },
      { x: 3, y: 3 },
      { x: 4, y: 4 },
      { x: 5, y: 5 },
    ]);

    expect(buf.renderData().map((p) => p.x)).toEqual([3, 4, 5]);
  });

  it('is idempotent, so a re-seed after an epoch clear rebuilds the same series', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    const history = [
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ];

    buf.seed(history);
    buf.push(300, 3);
    const before = buf.renderData();

    buf.clear(); // what a gap re-snapshot does to every buffer
    buf.seed(history);

    expect(buf.renderData()).toEqual(before.filter((p) => p.x !== 300));
  });

  it('leaves the buffer and its drop counter untouched for an empty seed', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(100, 1);
    buf.renderData(); // consume dirty

    buf.seed([]);

    expect(buf.dirty).toBe(false);
    expect(buf.outOfOrderDrops).toBe(0);
  });

  it('ignores non-finite seeded points rather than poisoning the axis', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });

    buf.seed([
      { x: 100, y: 1 },
      { x: Number.NaN, y: 2 },
      { x: 200, y: Number.POSITIVE_INFINITY },
    ]);

    expect(buf.renderData()).toEqual([{ x: 100, y: 1 }]);
  });
});

describe('SeriesBuffer — a seed is reclaimable (epoch/scope change, #136)', () => {
  it('drops the PREVIOUS seed rather than merging the new one on top', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.seed([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ]);

    // A link re-point or a source restart re-harvests a different scope/epoch. Merging would leave
    // the chart showing the previous instrument's past, or samples the server deliberately dropped.
    buf.seed([{ x: 500, y: 5 }]);

    expect(buf.renderData()).toEqual([{ x: 500, y: 5 }]);
  });

  it('an EMPTY seed reclaims the previous one — "this scope has no history" is an answer', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.seed([{ x: 100, y: 1 }]);

    buf.seed([]);

    expect(buf.renderData()).toEqual([]);
  });

  it('never reclaims a point a LIVE push has claimed', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.seed([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ]);
    buf.push(200, 99); // a live observation landing on a previously-seeded x (last-writer-wins)
    buf.push(300, 3); // and one beyond it

    buf.seed([]);

    // x=100 was only ever seeded, so it goes; 200 became an observation and 300 always was.
    expect(buf.renderData()).toEqual([
      { x: 200, y: 99 },
      { x: 300, y: 3 },
    ]);
  });

  it('a push REJECTED as out-of-order does not claim the x from the seed', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.seed([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ]);
    buf.push(300, 3);
    buf.push(100, 99); // older than the newest retained point — append mode ignores it (#80)

    buf.seed([]);

    // The push never took effect, so x=100 is still the seed's and goes with it.
    expect(buf.renderData()).toEqual([{ x: 300, y: 3 }]);
    expect(buf.outOfOrderDrops).toBe(1);
  });

  it('re-seeding the SAME history is stable, not cumulative', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    const history = [
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ];
    buf.seed(history);
    buf.push(300, 3);

    buf.seed(history);
    buf.seed(history);

    expect(buf.renderData()).toEqual([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
      { x: 300, y: 3 },
    ]);
  });
});

describe('SeriesBuffer — update-mode seeds carry the same ownership (#136)', () => {
  it('reclaims a previous seed and never reclaims a live-written key', () => {
    // No production path seeds an update-mode feed today; the point is that the primitive has ONE
    // contract rather than two waiting for a future consumer to discover the difference.
    const buf = new SeriesBuffer({ historyDepth: 10, mode: 'update' });
    buf.seed([
      { x: 100, y: 1 },
      { x: 200, y: 2 },
    ]);
    buf.push(200, 99); // a live observation claims that key

    buf.seed([{ x: 300, y: 3 }]);

    expect(buf.renderData().sort((a, b) => a.x - b.x)).toEqual([
      { x: 200, y: 99 },
      { x: 300, y: 3 },
    ]);
  });
});

describe('SeriesBuffer — setClip (the chart range lever, #137)', () => {
  const filled = (): SeriesBuffer => {
    const buf = new SeriesBuffer({ historyDepth: 100 });
    for (let x = 1; x <= 10; x++) {
      buf.push(x * 100, x);
    }
    return buf;
  };

  it('clips rendering to the range without touching retention', () => {
    const buf = filled();
    buf.setClip({ min: 800, max: 1000 });

    expect(buf.renderData().map((p) => p.x)).toEqual([800, 900, 1000]);
    expect(buf.rawLength).toBe(10); // retention is untouched — clearing restores the whole series

    buf.setClip(undefined);
    expect(buf.renderData()).toHaveLength(10);
  });

  it('clips BEFORE downsampling, so a short range keeps its detail', () => {
    // The reason the range is a buffer clip and not an axis window: windowing the axis would show a
    // slice of an already-downsampled whole, so a short range over dense history under-renders.
    const dense = new SeriesBuffer({ historyDepth: 1000, maxPoints: 5 });
    for (let x = 0; x < 1000; x++) {
      dense.push(x, x);
    }
    dense.setClip({ min: 995, max: 999 });

    // Five points survive the clip and fit the budget exactly — none are downsampled away.
    expect(dense.renderData().map((p) => p.x)).toEqual([995, 996, 997, 998, 999]);
  });

  it('is idempotent by VALUE so an idle chart does not repaint forever', () => {
    // The chart re-applies the same range on every flush, and a dirty buffer is what schedules a
    // repaint — an unconditional dirty here would defeat the hidden-panel paint pause.
    const buf = filled();
    buf.setClip({ min: 800, max: 1000 });
    buf.renderData(); // consume dirty

    buf.setClip({ min: 800, max: 1000 });
    expect(buf.dirty).toBe(false);

    buf.setClip({ min: 700, max: 1000 });
    expect(buf.dirty).toBe(true);
  });

  it('does not fight setWindow: a resize keeps the clip, a clip keeps the budget', () => {
    const buf = filled();
    buf.setClip({ min: 800, max: 1000 });
    buf.setWindow(400); // a resize
    expect(buf.renderData().map((p) => p.x)).toEqual([800, 900, 1000]);
  });

  it('reports the newest retained x in both modes — the chart-wide range anchor', () => {
    expect(filled().newestX()).toBe(1000);
    const keyed = new SeriesBuffer({ historyDepth: 10, mode: 'update' });
    keyed.push(500, 1);
    keyed.push(100, 2);
    expect(keyed.newestX()).toBe(500);
    expect(new SeriesBuffer({ historyDepth: 10 }).newestX()).toBeUndefined();
  });
});

describe('SeriesBuffer.alignPoints (#280, line-bar-area.md T26)', () => {
  it('sorts an update-mode buffer by x (a map in insertion order is not)', () => {
    const buf = new SeriesBuffer({ historyDepth: 10, mode: 'update' });
    buf.push(3, 30);
    buf.push(1, 10);
    buf.push(2, 20);
    expect(buf.alignPoints().points.map((p) => p.x)).toEqual([1, 2, 3]);
  });

  it('returns the raw points inside the clip plus the carry-in before it, not the LTTB output', () => {
    const buf = new SeriesBuffer({ historyDepth: 100, maxPoints: 3 });
    for (let x = 0; x < 10; x += 1) {
      buf.push(x, (x % 3) * 10);
    }
    buf.setClip({ min: 2.5, max: 9 });
    const { points, carry } = buf.alignPoints();
    expect(points.map((p) => p.x)).toEqual([3, 4, 5, 6, 7, 8, 9]);
    expect(carry).toEqual({ x: 2, y: 20 });
    // renderData thins the same window to the budget of 3.
    expect(buf.renderData()).toHaveLength(3);
  });

  it('has no carry-in when no point precedes the clip, and none without a clip', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(5, 1);
    buf.push(6, 2);
    buf.setClip({ min: 0, max: 10 });
    expect(buf.alignPoints().carry).toBeUndefined();
    buf.setClip(undefined);
    expect(buf.alignPoints()).toEqual({
      points: [
        { x: 5, y: 1 },
        { x: 6, y: 2 },
      ],
    });
  });

  it('consumes the dirty flag, as renderData does', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.push(1, 1);
    expect(buf.dirty).toBe(true);
    buf.alignPoints();
    expect(buf.dirty).toBe(false);
  });

  it('exposes the render budget setWindow derives (2 × width)', () => {
    const buf = new SeriesBuffer({ historyDepth: 10 });
    buf.setWindow(300);
    expect(buf.renderBudget).toBe(600);
  });

  it('caps the width budget by maxPoints: min(maxPoints, 2 × width) (#341, charts.md T6)', () => {
    const buf = new SeriesBuffer({ historyDepth: 10_000, maxPoints: 50 });
    for (let x = 0; x < 4000; x++) {
      buf.push(x, Math.sin(x / 20));
    }
    buf.setWindow(400); // 2 × 400 = 800 > 50: maxPoints still governs after a resize
    expect(buf.renderBudget).toBe(50);
    expect(buf.renderData().length).toBeLessThanOrEqual(50);
    buf.setWindow(10); // 2 × 10 = 20 < 50: a narrow panel still draws fewer
    expect(buf.renderBudget).toBe(20);
    expect(buf.renderData()).toHaveLength(20);
  });

  it('treats a non-finite maxPoints as no cap, so a NaN cannot stick past setWindow', () => {
    for (const maxPoints of [Number.NaN, Number.POSITIVE_INFINITY]) {
      const buf = new SeriesBuffer({ historyDepth: 10, maxPoints });
      expect(buf.renderBudget).toBe(10);
      buf.setWindow(300);
      expect(buf.renderBudget).toBe(600);
    }
  });
});
