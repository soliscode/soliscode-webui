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

  it('converts a timestamp-micros x to epoch millis when the binding asks (#111)', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer: buf } = store.series({
      xColumn: 'ts',
      yColumn: 'px',
      keyFilter: 'AAPL',
      depth: 100,
      xMicrosToMillis: true,
    });
    // The wire FieldValue for a `timestamp` column is epoch MICROSECONDS; ECharts' time axis
    // wants millis. 1_700_000_000_123_456 µs → 1_700_000_000_123.456 ms (sub-ms kept).
    store.applyDelta(
      delta({
        upserts: [row(0, 'AAPL', { ts: 1_700_000_000_123_456, px: 100 })],
        totalRows: 1,
      })
    );
    run();
    expect(buf.renderData()).toEqual([{ x: 1_700_000_000_123.456, y: 100 }]);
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

  it('a pending keep-alive flush after dispose reaches no detached listener', () => {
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
      // dispose re-arms the pending batch (so a REUSED store still flushes it — #79), but it detached
      // the listener, so when that flush runs it notifies nobody. A true unmount thus reaches no consumer.
      vi.advanceTimersByTime(1000);
      expect(notifications).toBe(0);
    } finally {
      vi.useRealTimers();
    }
  });

  it('flushes an armed batch after a hidden readopt even with NO further delta — #79', () => {
    vi.useFakeTimers();
    try {
      const { raf } = fakeRaf();
      const store = new PanelStore(raf);
      store.setKeepAlive(true);
      store.applyDelta(delta({ upserts: [row(0, 'a', { p: '1' })], totalRows: 1 })); // pending while hidden

      store.dispose(); // readopt disposes + re-subscribes the same store; the batch stays armed

      // Re-subscribe, STILL hidden, and — critically — send no further delta.
      let notifications = 0;
      store.onChange(() => {
        notifications += 1;
      });
      store.setKeepAlive(true);

      // The re-armed keep-alive timer must still fire and flush the pre-dispose batch through the rebuilt
      // pump. The old no-drain-only fix stranded it here (no timer, no next delta) → stale forever.
      vi.advanceTimersByTime(1000);
      expect(notifications).toBe(1);
      expect(store.rows()[0]?.fields.p).toBe('1');
    } finally {
      vi.useRealTimers();
    }
  });

  it('flushes an armed batch when a hidden readopt then becomes visible with no delta — #79', () => {
    vi.useFakeTimers();
    try {
      const { raf } = fakeRaf();
      const store = new PanelStore(raf);
      store.setKeepAlive(true);
      store.applyDelta(delta({ upserts: [row(0, 'a', { p: '1' })], totalRows: 1 }));

      store.dispose();

      let notifications = 0;
      store.onChange(() => {
        notifications += 1;
      });
      // Re-adopt is now VISIBLE: the existing setKeepAlive(false) path must find the re-armed timer and
      // flush the batch immediately, rather than skipping the flush because "there was no timer".
      store.setKeepAlive(false);
      expect(notifications).toBe(1);
      expect(store.rows()[0]?.fields.p).toBe('1');
    } finally {
      vi.useRealTimers();
    }
  });

  it('runs an armed repoint clear across a hidden readopt with no delta — #79 (not just plain pending)', () => {
    vi.useFakeTimers();
    try {
      const { raf, run } = fakeRaf();
      const store = new PanelStore(raf);
      store.applySnapshot([row(0, 'a', { p: '1' }), row(1, 'b', { p: '2' })], 2);
      run();
      expect(store.rows().map((r) => r.key)).toEqual(['a', 'b']);

      store.setKeepAlive(true);
      store.repoint(); // arm a scope-clear (link resubscribe) while hidden — repointPending, not a delta

      store.dispose(); // readopt: the armed repoint must not be stranded

      store.onChange(() => undefined);
      store.setKeepAlive(true); // still hidden
      // No delta. The re-armed keep-alive timer must still fire the epoch/scope clear.
      vi.advanceTimersByTime(1000);
      expect(store.rows()).toEqual([]); // prior scope dropped — the armed repoint executed
    } finally {
      vi.useRealTimers();
    }
  });

  it('stays schedulable after dispose-then-reuse while hidden (does not freeze) — #79', () => {
    vi.useFakeTimers();
    try {
      const { raf } = fakeRaf();
      const store = new PanelStore(raf);
      // Hidden keep-alive with a delta pending — the state a chart is in when a config change (readopt)
      // disposes + re-subscribes the SAME store. Old dispose() left scheduled/keepAlive set, so schedule()
      // no-op'd forever and setKeepAlive(true) early-returned: the chart froze permanently.
      store.setKeepAlive(true);
      store.applyDelta(delta({ upserts: [row(0, 'a', { p: '1' })], totalRows: 1 }));

      store.dispose(); // resets scheduling; leaves the pending delta intact (NOT drained into byKey)

      // dispose does not drain: the pending upsert is deferred, not applied to byKey here (draining would
      // bypass the series feed pumps that enforce append ordering, #80).
      expect(store.rows()).toEqual([]);

      // Re-subscribe the reused store (what the readopt does), still hidden.
      let notifications = 0;
      store.onChange(() => {
        notifications += 1;
      });
      store.setKeepAlive(true); // re-establishes keep-alive on the reset store (was a stale-value no-op)

      // A new delta must schedule a keep-alive flush again — the freeze was that it never did — and the
      // pre-dispose pending upsert flushes WITH it (not stranded), through the rebuilt pump.
      store.applyDelta(delta({ upserts: [row(1, 'b', { p: '2' })], totalRows: 2 }));
      expect(notifications).toBe(0); // still within the ~1 Hz window
      vi.advanceTimersByTime(1000);
      expect(notifications).toBe(1); // flushed — the store is alive, not frozen
      expect(store.rows().map((r) => [r.key, r.fields.p])).toEqual([
        ['a', '1'], // the pre-dispose pending upsert was not lost
        ['b', '2'],
      ]);

      // And it still reverts to the per-frame cadence when shown.
      store.setKeepAlive(false);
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

  it('re-seeds an append series from committed state after dispose, without regressing to a pending older point — #79/#80', () => {
    vi.useFakeTimers();
    try {
      const { raf, run } = fakeRaf();
      const store = new PanelStore(raf);
      const first = store.series({
        xColumn: 'ts',
        yColumn: 'px',
        keyFilter: 'a',
        mode: 'append',
        depth: 100,
      });

      // Live series reaches x=2 (committed), then a hidden keep-alive patch regresses the row to an OLDER
      // x=1 and is left PENDING (uncommitted).
      store.applyDelta(delta({ upserts: [row(0, 'a', { ts: 1, px: 10 })], totalRows: 1 }));
      run();
      store.applyDelta(delta({ patches: [row(0, 'a', { ts: 2, px: 20 })], totalRows: 1 }));
      run();
      expect(first.buffer.renderData()).toEqual([
        { x: 1, y: 10 },
        { x: 2, y: 20 },
      ]);
      store.setKeepAlive(true);
      store.applyDelta(delta({ patches: [row(0, 'a', { ts: 1, px: 99 })], totalRows: 1 })); // older x, pending

      // Readopt: dispose the store + its buffer, then re-subscribe a fresh feed (same store).
      first.dispose();
      store.dispose();
      const second = store.series({
        xColumn: 'ts',
        yColumn: 'px',
        keyFilter: 'a',
        mode: 'append',
        depth: 100,
      });

      // The fresh buffer seeded from COMMITTED byKey (ts=2) — NOT the pending regressed ts=1. If dispose
      // had drained the pending patch into byKey (bypassing the buffer's #80 ordering), this would seed
      // at x=1 and the drop would be uncounted — the exact regression the review caught.
      expect(second.buffer.renderData()).toEqual([{ x: 2, y: 20 }]);
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('PanelStore re-snapshot (GAP recovery)', () => {
  it('keeps the stale rows rendered while recovering, then swaps atomically on commit + new data', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    let notifications = 0;
    store.onChange(() => {
      notifications += 1;
    });
    store.applySnapshot([row(0, 'a', { p: '1' }), row(1, 'b', { p: '2' })], 2);
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b']);
    expect(store.status()).toBe('live');

    // Arm: the worker is re-SUBSCRIBING. Status flips, but the OLD rows stay rendered (no flush).
    store.beginResnapshot();
    expect(store.status()).toBe('gap_recovering');
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b']); // stale kept
    notifications = 0;
    run(); // a frame with nothing committed must NOT swap/blank
    expect(store.rows().map((r) => r.key)).toEqual(['a', 'b']);
    expect(store.status()).toBe('gap_recovering');
    expect(notifications).toBe(0);

    // Commit (SUBSCRIBED echo) + the new-epoch snapshot, then one frame: atomic swap to the new rows.
    store.commitResnapshot();
    store.applyDelta(delta({ upserts: [row(0, 'c', { p: '3' })], totalRows: 1 }));
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['c']); // 'a'/'b' gone — no mixed epoch
    expect(store.total()).toBe(1);
    expect(store.status()).toBe('live');
    expect(notifications).toBe(1); // listeners saw exactly one transition, never an empty frame
  });

  it('swaps to an empty epoch on commit even when no new delta arrives (no silent staleness)', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a'), row(1, 'b')], 2);
    run();
    store.beginResnapshot();
    store.commitResnapshot(); // the re-SUBSCRIBED echo for a now-empty table; no deltas follow
    run();
    expect(store.rows()).toEqual([]); // stale rows dropped, not stranded
    expect(store.total()).toBe(0);
    expect(store.status()).toBe('live');
  });

  it('discards unflushed pre-gap deltas so they cannot leak into the new epoch', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a')], 1);
    run();
    store.applyDelta(delta({ upserts: [row(1, 'stale', { p: '9' })], totalRows: 2 })); // queued, not flushed
    store.beginResnapshot(); // drops the queued pre-gap delta
    store.commitResnapshot();
    store.applyDelta(delta({ upserts: [row(0, 'fresh', { p: '1' })], totalRows: 1 }));
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['fresh']); // 'stale' never applied
  });

  it('does not swap on a flush already scheduled before the re-snapshot is committed', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a')], 1);
    run();
    store.applyDelta(delta({ upserts: [row(1, 'b')], totalRows: 2 })); // schedules a flush
    store.beginResnapshot(); // armed but NOT committed; the scheduled flush must not blank the panel
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a']); // unchanged — no premature swap
    expect(store.status()).toBe('gap_recovering');
  });

  it('clears series buffers on the swap so no points cross the epoch boundary', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer } = store.series({ xColumn: 't', yColumn: 'v', mode: 'append', depth: 100 });
    store.applyDelta(delta({ upserts: [row(0, 'a', { t: 1, v: 10 })], totalRows: 1 }));
    run();
    expect(buffer.renderData()).toEqual([{ x: 1, y: 10 }]);

    store.beginResnapshot();
    store.commitResnapshot();
    store.applyDelta(delta({ upserts: [row(0, 'a', { t: 5, v: 50 })], totalRows: 1 }));
    run();
    expect(buffer.renderData()).toEqual([{ x: 5, y: 50 }]); // only the new epoch's point, x=1 dropped
  });

  it('emits status changes entering and leaving gap_recovering', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const seen: string[] = [];
    store.onStatusChange(() => {
      seen.push(store.status());
    });
    store.applySnapshot([row(0, 'a')], 1);
    run();
    store.beginResnapshot();
    store.commitResnapshot();
    store.applyDelta(delta({ upserts: [row(0, 'b')], totalRows: 1 }));
    run();
    expect(seen).toEqual(['gap_recovering', 'live']);
  });

  it('a second gap before the first swap cancels it and swaps only the latest epoch', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a')], 1);
    run();

    store.beginResnapshot(); // gap #1
    store.commitResnapshot(); // gap #1's echo arms the swap
    store.beginResnapshot(); // gap #2 arrives before #1's swap ran ⇒ cancels it
    run(); // the cancelled swap must NOT fire (would have shown epoch #1)
    expect(store.rows().map((r) => r.key)).toEqual(['a']); // still the original, still recovering
    expect(store.status()).toBe('gap_recovering');

    store.commitResnapshot(); // gap #2's echo
    store.applyDelta(delta({ upserts: [row(0, 'epoch2')], totalRows: 1 }));
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['epoch2']);
    expect(store.status()).toBe('live');
  });

  it('ignores commitResnapshot when no re-snapshot is armed (an ordinary resort echo)', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    store.applySnapshot([row(0, 'a')], 1);
    run();
    store.commitResnapshot(); // not recovering ⇒ no-op
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['a']);
    expect(store.status()).toBe('live');
  });
});

describe('PanelStore.repoint (link resubscribe re-scope, issue #58 item 4)', () => {
  it('drops the prior scope’s rows + series points on the next flush, WITHOUT gap_recovering', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const seen: string[] = [];
    store.onStatusChange(() => {
      seen.push(store.status());
    });
    // A single-series feed (no keyFilter) accumulates the windowed row's points by x — the residue path.
    const { buffer } = store.series({ xColumn: 't', yColumn: 'v', mode: 'append', depth: 100 });
    store.applyDelta(delta({ upserts: [row(0, 'AAPL', { t: 1, v: 10 })], totalRows: 1 }));
    run();
    store.applyDelta(delta({ upserts: [row(0, 'AAPL', { t: 2, v: 11 })], totalRows: 1 }));
    run();
    expect(buffer.renderData()).toEqual([
      { x: 1, y: 10 },
      { x: 2, y: 11 },
    ]);

    // Repoint to a new instrument: the prior points are dropped atomically with the new scope's first
    // rows — no bleed. The status never enters gap_recovering (a healthy re-scope, not a connection gap).
    store.repoint();
    store.applyDelta(delta({ upserts: [row(0, 'MSFT', { t: 9, v: 90 })], totalRows: 1 }));
    run();
    expect(store.rows().map((r) => r.key)).toEqual(['MSFT']);
    expect(buffer.renderData()).toEqual([{ x: 9, y: 90 }]); // AAPL's x=1,2 gone
    expect(store.status()).toBe('live');
    expect(seen).toEqual([]); // no gap_recovering transition emitted
  });

  it('clears to empty even when the new scope’s rows have not arrived yet (no stranded stale points)', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer } = store.series({ xColumn: 't', yColumn: 'v', mode: 'append', depth: 100 });
    store.applyDelta(delta({ upserts: [row(0, 'AAPL', { t: 1, v: 10 })], totalRows: 1 }));
    run();

    store.repoint(); // the filter changed; the new rows are still in flight
    run();
    expect(store.rows()).toEqual([]);
    expect(buffer.renderData()).toEqual([]);
    expect(store.total()).toBe(0);
    expect(store.status()).toBe('live');
  });

  it('drops queued-but-unflushed old-scope deltas so the clear is not immediately re-seeded', () => {
    const { raf, run } = fakeRaf();
    const store = new PanelStore(raf);
    const { buffer } = store.series({ xColumn: 't', yColumn: 'v', mode: 'append', depth: 100 });
    store.applyDelta(delta({ upserts: [row(0, 'AAPL', { t: 1, v: 10 })], totalRows: 1 }));
    run();

    // An old-scope delta arrives but hasn't flushed yet, THEN the repoint fires (link changed).
    store.applyDelta(delta({ upserts: [row(0, 'AAPL', { t: 2, v: 11 })], totalRows: 1 }));
    store.repoint(); // must discard the queued old-scope delta, like beginResnapshot
    run();
    expect(store.rows()).toEqual([]); // the queued 'AAPL' upsert did NOT re-seed after the clear
    expect(buffer.renderData()).toEqual([]);
    expect(store.total()).toBe(0);
  });
});
