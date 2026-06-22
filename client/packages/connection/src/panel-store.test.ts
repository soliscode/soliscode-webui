import { describe, expect, it, vi } from 'vitest';

import { PanelStore } from './panel-store.js';
import type { DecodedDelta, DecodedRow } from './status.js';

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}

function row(
  index: number,
  key: string,
  fields: Record<string, string | number | boolean> = {}
): DecodedRow {
  return { index, key, fields };
}

/** A controllable rAF: callbacks queue until `run()` drains them. */
function fakeRaf(): { raf: (cb: () => void) => void; run: () => void } {
  const queue: Array<() => void> = [];
  return {
    raf: (cb) => {
      queue.push(cb);
    },
    run: () => {
      queue.splice(0).forEach((cb) => {
        cb();
      });
    },
  };
}

describe('PanelStore', () => {
  it('coalesces a burst of deltas onto one frame and orders rows by index', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    let notifications = 0;
    store.onChange(() => {
      notifications += 1;
    });

    store.applyDelta(
      delta({ upserts: [row(1, 'b', { p: '2' }), row(0, 'a', { p: '1' })], totalRows: 2 })
    );
    store.applyDelta(delta({ patches: [row(0, 'a', { p: '9' })], totalRows: 2 }));
    expect(store.rows()).toEqual([]); // nothing applied before the frame runs

    run();
    expect(notifications).toBe(1); // both deltas coalesced into one render
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b']);
    expect(store.rows()[0]?.fields.p).toBe('9');
    expect(store.total()).toBe(2);
  });

  it('applies deletes and moves', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a'), row(1, 'b'), row(2, 'c')], 3);
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b', 'c']);

    store.applyDelta(
      delta({
        deletes: [{ index: 1, key: 'b' }],
        moves: [{ fromIndex: 2, toIndex: 1, key: 'c' }],
        totalRows: 2,
      })
    );
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'c']);
    expect(store.size()).toBe(2);
    expect(store.total()).toBe(2);
  });

  it('drops a patch for an unknown key (a gap) rather than rendering a partial row', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applyDelta(delta({ patches: [row(0, 'z', { p: '5' })], totalRows: 1 }));
    run();
    expect(store.rows()).toEqual([]);
    expect(store.size()).toBe(0);
  });

  it('flush is a no-op with nothing pending and onChange can be removed', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    let notifications = 0;
    const off = store.onChange(() => {
      notifications += 1;
    });
    store.flush(); // nothing pending
    expect(notifications).toBe(0);

    off();
    store.applyDelta(delta({ upserts: [row(0, 'a')], totalRows: 1 }));
    run();
    expect(notifications).toBe(0); // listener removed
    expect(store.size()).toBe(1);
  });
});

// Volume regression guard for the hot path (grid.md Performance notes). Not a timing assertion (those
// flake on shared CI — perf is *measured* via `pnpm bench`, see panel-store.bench.ts); these exercise
// apply() at scale and assert correctness, so an accidental O(n²) / wrong-key regression surfaces.
describe('PanelStore at scale (hot-path correctness)', () => {
  const COLS = 6;
  function bulk(count: number, generation: number): DecodedRow[] {
    const rows: DecodedRow[] = [];
    for (let i = 0; i < count; i += 1) {
      const fields: Record<string, number> = {};
      for (let c = 0; c < COLS; c += 1) {
        fields[`c${String(c)}`] = generation + i + c;
      }
      rows.push({ index: i, key: `k${String(i)}`, fields });
    }
    return rows;
  }

  it('applies a 10k-row snapshot then a full 10k×6 patch (60k changed cells) correctly', () => {
    const store = new PanelStore((cb) => {
      cb();
    });
    store.applySnapshot(bulk(10_000, 0), 10_000);
    expect(store.size()).toBe(10_000);
    store.applyDelta(delta({ patches: bulk(10_000, 1000), totalRows: 10_000 }));
    const rows = store.rows();
    expect(rows).toHaveLength(10_000);
    expect(rows[0]?.index).toBe(0); // rows() stays index-ordered
    expect(rows.at(-1)?.index).toBe(9_999);
    expect(rows.find((r) => r.key === 'k4242')?.fields['c3']).toBe(1000 + 4242 + 3); // patched by key
  });

  it('deletes + re-adds across a large set without leaking keys', () => {
    const store = new PanelStore((cb) => {
      cb();
    });
    store.applySnapshot(bulk(5_000, 0), 5_000);
    store.applyDelta(
      delta({
        deletes: Array.from({ length: 5_000 }, (_, i) => ({ index: i, key: `k${String(i)}` })),
        totalRows: 0,
      })
    );
    expect(store.size()).toBe(0);
    store.applySnapshot(bulk(3_000, 0), 3_000);
    expect(store.size()).toBe(3_000);
  });
});

describe('PanelStore.series', () => {
  it('feeds a SeriesBuffer from row deltas (append time series, scoped by keyFilter)', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer: buf } = store.series({
      xColumn: 'ts',
      yColumn: 'px',
      keyFilter: 'AAPL',
      depth: 100,
    });

    store.applyDelta(
      delta({
        upserts: [row(0, 'AAPL', { ts: 1, px: 100 }), row(1, 'MSFT', { ts: 1, px: 50 })],
        totalRows: 2,
      })
    );
    run();
    // px arrives as a decimal *string* (the FieldVal reality) → coerced to a finite number.
    store.applyDelta(delta({ patches: [row(0, 'AAPL', { ts: 2, px: '101.5' })], totalRows: 2 }));
    run();

    // Only AAPL's points accumulate (MSFT is filtered out by keyFilter).
    expect(buf.renderData()).toEqual([
      { x: 1, y: 100 },
      { x: 2, y: 101.5 },
    ]);
  });

  it('feeds one point per key in update mode (no keyFilter)', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer: buf } = store.series({
      xColumn: 'x',
      yColumn: 'y',
      mode: 'update',
      depth: 100,
    });

    store.applyDelta(
      delta({ upserts: [row(0, 'a', { x: 1, y: 10 }), row(1, 'b', { x: 2, y: 20 })], totalRows: 2 })
    );
    run();
    store.applyDelta(delta({ patches: [row(0, 'a', { x: 1, y: 15 })], totalRows: 2 }));
    run();

    expect(buf.renderData()).toEqual([
      { x: 1, y: 15 }, // updated
      { x: 2, y: 20 },
    ]);
  });

  it('dispose() stops the feed', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer: buf } = store.series({
      xColumn: 'ts',
      yColumn: 'px',
      keyFilter: 'a',
      depth: 100,
    });
    store.applyDelta(delta({ upserts: [row(0, 'a', { ts: 1, px: 100 })], totalRows: 1 }));
    run();
    store.dispose();
    store.applyDelta(delta({ patches: [row(0, 'a', { ts: 2, px: 200 })], totalRows: 1 }));
    run();
    expect(buf.renderData()).toEqual([{ x: 1, y: 100 }]); // no point added after dispose
  });

  it('the per-feed dispose stops only that feed, leaving the others live', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const a = store.series({ xColumn: 'ts', yColumn: 'px', keyFilter: 'a', depth: 100 });
    const b = store.series({ xColumn: 'ts', yColumn: 'px', keyFilter: 'b', depth: 100 });
    store.applyDelta(
      delta({
        upserts: [row(0, 'a', { ts: 1, px: 10 }), row(1, 'b', { ts: 1, px: 20 })],
        totalRows: 2,
      })
    );
    run();

    a.dispose(); // evict just feed 'a'
    store.applyDelta(
      delta({
        patches: [row(0, 'a', { ts: 2, px: 11 }), row(1, 'b', { ts: 2, px: 21 })],
        totalRows: 2,
      })
    );
    run();

    expect(a.buffer.renderData()).toEqual([{ x: 1, y: 10 }]); // 'a' frozen after its dispose
    expect(b.buffer.renderData()).toEqual([
      { x: 1, y: 20 },
      { x: 2, y: 21 },
    ]); // 'b' still pumping
  });
});

describe('PanelStore.setKeepAlive', () => {
  it('coalesces deltas at ~1 Hz keep-alive while hidden', () => {
    vi.useFakeTimers();
    try {
      const { raf } = fakeRaf();
      const store = new PanelStore(raf);
      let notifications = 0;
      store.onChange(() => {
        notifications += 1;
      });
      store.setKeepAlive(true);

      store.applyDelta(delta({ upserts: [row(0, 'a', { p: '1' })], totalRows: 1 }));
      store.applyDelta(delta({ patches: [row(0, 'a', { p: '2' })], totalRows: 1 }));
      expect(store.rows()).toEqual([]); // nothing applied within the 1 s window
      expect(notifications).toBe(0);

      vi.advanceTimersByTime(1000);
      expect(notifications).toBe(1); // one coalesced flush
      expect(store.rows()[0]?.fields.p).toBe('2');
    } finally {
      vi.useRealTimers();
    }
  });

  it('flushes immediately and reverts to the rAF cadence when becoming visible', () => {
    vi.useFakeTimers();
    try {
      const { raf, run } = fakeRaf();
      const store = new PanelStore(raf);
      let notifications = 0;
      store.onChange(() => {
        notifications += 1;
      });
      store.setKeepAlive(true);
      store.applyDelta(delta({ upserts: [row(0, 'a', { p: '1' })], totalRows: 1 }));

      store.setKeepAlive(false); // becoming visible → flush the pending batch now
      expect(notifications).toBe(1);
      expect(store.rows()[0]?.fields.p).toBe('1');
      vi.advanceTimersByTime(1000); // the dropped keep-alive timer does not double-flush
      expect(notifications).toBe(1);

      // Subsequent deltas ride the per-frame rAF again.
      store.applyDelta(delta({ patches: [row(0, 'a', { p: '2' })], totalRows: 1 }));
      expect(notifications).toBe(1);
      run();
      expect(notifications).toBe(2);
    } finally {
      vi.useRealTimers();
    }
  });

  it('cancels a pending keep-alive flush on dispose', () => {
    vi.useFakeTimers();
    try {
      const { raf } = fakeRaf();
      const store = new PanelStore(raf);
      let notifications = 0;
      store.onChange(() => {
        notifications += 1;
      });
      store.setKeepAlive(true);
      store.applyDelta(delta({ upserts: [row(0, 'a')], totalRows: 1 }));

      store.dispose();
      vi.advanceTimersByTime(1000);
      expect(notifications).toBe(0); // timer cancelled
    } finally {
      vi.useRealTimers();
    }
  });

  it('coarsens an append series to one point per keep-alive flush while hidden', () => {
    vi.useFakeTimers();
    try {
      const { raf } = fakeRaf();
      const store = new PanelStore(raf);
      const { buffer: buf } = store.series({
        xColumn: 'ts',
        yColumn: 'px',
        keyFilter: 'a',
        mode: 'append',
        depth: 100,
      });
      store.setKeepAlive(true);

      // Several advancing ticks within one window collapse to the latest row state at the flush.
      store.applyDelta(delta({ upserts: [row(0, 'a', { ts: 1, px: 10 })], totalRows: 1 }));
      store.applyDelta(delta({ patches: [row(0, 'a', { ts: 2, px: 20 })], totalRows: 1 }));
      store.applyDelta(delta({ patches: [row(0, 'a', { ts: 3, px: 30 })], totalRows: 1 }));

      vi.advanceTimersByTime(1000);
      expect(buf.renderData()).toEqual([{ x: 3, y: 30 }]); // one point (latest), not three
    } finally {
      vi.useRealTimers();
    }
  });
});
