import { describe, expect, it, vi } from 'vitest';

import { createFrameScheduler, type FrameScheduler, type Raf } from './frame-scheduler.js';

/** A test handle whose `raf()` re-enqueues the recording callback (no arg needed). */
interface Recording {
  raf: () => void;
  dispose: () => void;
}

/**
 * A deterministic frame loop: `raf` stores the single queued callback (the scheduler self-guards to one
 * in flight), `tick()` runs it, and `now()` reads a clock the test advances — member callbacks advance
 * it to simulate per-frame work, so the budget/cohort/recovery state machine is fully observable.
 */
function harness(): {
  raf: Raf;
  now: () => number;
  rafCalls: () => number;
  pending: () => boolean;
  advance: (ms: number) => void;
  tick: () => void;
} {
  let queued: (() => void) | null = null;
  let rafCalls = 0;
  let nowMs = 0;
  return {
    raf: (cb) => {
      rafCalls += 1;
      queued = cb;
    },
    now: () => nowMs,
    rafCalls: () => rafCalls,
    pending: () => queued !== null,
    advance: (ms) => {
      nowMs += ms;
    },
    tick: () => {
      const cb = queued;
      queued = null;
      cb?.();
    },
  };
}

/** A member whose enqueued callback records the run (by id) and advances the clock by `workMs`. */
function recordingMember(
  scheduler: FrameScheduler,
  h: ReturnType<typeof harness>,
  id: string,
  log: string[],
  workMs: number
): Recording {
  const m = scheduler.member();
  return {
    raf: () => {
      m.raf(() => {
        log.push(id);
        h.advance(workMs);
      });
    },
    dispose: () => {
      m.dispose();
    },
  };
}

describe('createFrameScheduler', () => {
  it('drives many members from ONE shared rAF and runs them in a single frame', () => {
    const h = harness();
    const s = createFrameScheduler({ raf: h.raf, now: h.now });
    const log: string[] = [];
    const a = recordingMember(s, h, 'a', log, 1);
    const b = recordingMember(s, h, 'b', log, 1);
    const c = recordingMember(s, h, 'c', log, 1);

    a.raf();
    b.raf();
    c.raf();
    expect(h.rafCalls()).toBe(1); // three members, one real rAF
    h.tick();
    expect(log.sort()).toEqual(['a', 'b', 'c']);
    expect(h.pending()).toBe(false); // nothing left ⇒ no further frame
  });

  it('coalesces last-wins per member per frame', () => {
    const h = harness();
    const s = createFrameScheduler({ raf: h.raf, now: h.now });
    const m = s.member();
    const log: string[] = [];
    m.raf(() => log.push('first'));
    m.raf(() => log.push('second'));
    h.tick();
    expect(log).toEqual(['second']);
  });

  it('enters degraded after enterFrames over-budget frames and then runs alternate cohorts', () => {
    const h = harness();
    const s = createFrameScheduler({
      raf: h.raf,
      now: h.now,
      budgetMs: 8,
      enterFrames: 2,
      exitFrames: 100, // keep the probe out of the way
    });
    const log: string[] = [];
    const a = recordingMember(s, h, 'a', log, 5); // a → cohort 0
    const b = recordingMember(s, h, 'b', log, 5); // b → cohort 1; both ⇒ 10ms > 8 budget

    const driveBoth = (): void => {
      a.raf();
      b.raf();
      h.tick();
    };

    driveBoth(); // frame 1: both run (10ms over budget), overStreak 1
    expect(s.degraded).toBe(false);
    driveBoth(); // frame 2: over budget again ⇒ enter degraded
    expect(s.degraded).toBe(true);
    expect(log.length).toBe(4); // both members ran on each of the two healthy frames

    log.length = 0;
    a.raf();
    b.raf();
    h.tick(); // first degraded frame: only one cohort
    const firstCohort = [...log];
    expect(firstCohort.length).toBe(1);
    h.tick(); // the other cohort's pending work carries to the very next frame (≤2 frames, no starve)
    expect(log.length).toBe(2);
    expect(log.sort()).toEqual(['a', 'b']); // both ran across the two frames, one per frame
  });

  it('recovers only on a full-work probe frame that is genuinely under budget', () => {
    const h = harness();
    const s = createFrameScheduler({
      raf: h.raf,
      now: h.now,
      budgetMs: 8,
      enterFrames: 2,
      exitFrames: 3,
    });
    let work = 5;
    const a = s.member();
    const b = s.member();
    const enqueue = (): void => {
      a.raf(() => {
        h.advance(work);
      });
      b.raf(() => {
        h.advance(work);
      });
    };

    enqueue();
    h.tick();
    enqueue();
    h.tick(); // two 10ms frames ⇒ degraded
    expect(s.degraded).toBe(true);

    // Lighten the load. The cohort (half-work) frames read under budget but must NOT exit — only a
    // full-work probe proves recovery. With exitFrames=3 the 4th degraded frame is the probe.
    work = 1;
    enqueue();
    h.tick();
    expect(s.degraded).toBe(true); // cohort frame, not a probe
    enqueue();
    h.tick();
    expect(s.degraded).toBe(true);
    enqueue();
    h.tick();
    expect(s.degraded).toBe(true);
    enqueue();
    h.tick(); // probe frame: full work = 2ms < 8 ⇒ recovered
    expect(s.degraded).toBe(false);
  });

  it('stays degraded when the probe frame is still over budget', () => {
    const h = harness();
    const s = createFrameScheduler({
      raf: h.raf,
      now: h.now,
      budgetMs: 8,
      enterFrames: 2,
      exitFrames: 2,
    });
    const a = s.member();
    const b = s.member();
    const enqueue = (): void => {
      a.raf(() => {
        h.advance(5);
      });
      b.raf(() => {
        h.advance(5);
      });
    };
    enqueue();
    h.tick();
    enqueue();
    h.tick(); // degraded
    expect(s.degraded).toBe(true);
    // Still heavy. Probe (full work = 10ms > 8) must keep it degraded.
    enqueue();
    h.tick();
    enqueue();
    h.tick(); // probe @ exitFrames=2
    expect(s.degraded).toBe(true);
  });

  it('snapshot-then-run: a callback that enqueues another member defers it to a future frame (no double-run, no starvation)', () => {
    const h = harness();
    const s = createFrameScheduler({ raf: h.raf, now: h.now });
    const log: string[] = [];
    const b = s.member();
    const a = s.member();
    // a's callback re-enqueues b synchronously, mimicking a store flush whose notify drives requestPaint.
    a.raf(() => {
      log.push('a');
      b.raf(() => log.push('b'));
    });
    h.tick(); // frame 1: a runs; b was enqueued mid-run ⇒ NOT this frame
    expect(log).toEqual(['a']);
    expect(h.pending()).toBe(true); // b is pending for the next frame
    h.tick(); // frame 2: b runs exactly once
    expect(log).toEqual(['a', 'b']);
    expect(h.pending()).toBe(false);
  });

  it('keeps cohorts balanced (±1) as members are added and disposed', () => {
    const h = harness();
    const s = createFrameScheduler({
      raf: h.raf,
      now: h.now,
      budgetMs: 8,
      enterFrames: 1,
      exitFrames: 100,
    });
    const log: string[] = [];
    // 6 members alternate cohorts 0,1,0,1,0,1.
    const members = Array.from({ length: 6 }, (_, i) => recordingMember(s, h, String(i), log, 5));
    // Dispose the three even-index members — all cohort 0 — skewing the split to 0/3.
    members[0]?.dispose();
    members[2]?.dispose();
    members[4]?.dispose();
    // Three fresh members must each join the now-smaller cohort 0, rebalancing to 3/3.
    const fresh = Array.from({ length: 3 }, (_, i) =>
      recordingMember(s, h, `f${String(i)}`, log, 5)
    );
    const live = [members[1], members[3], members[5], ...fresh];

    const enqueueAll = (): void => {
      for (const m of live) {
        m?.raf();
      }
    };
    enqueueAll();
    h.tick(); // healthy but over budget (6×5=30>8, enterFrames=1) ⇒ degrades after this frame
    expect(s.degraded).toBe(true);

    // A degraded frame must run exactly half the 6 live members — proving the 3/3 balance held.
    log.length = 0;
    enqueueAll();
    h.tick();
    expect(log.length).toBe(3);
  });

  it('dispose() stops the loop and member.dispose() drops pending work', () => {
    const h = harness();
    const s = createFrameScheduler({ raf: h.raf, now: h.now });
    const log: string[] = [];
    const a = recordingMember(s, h, 'a', log, 1);
    const b = recordingMember(s, h, 'b', log, 1);

    a.raf();
    b.dispose(); // a disposed member never runs...
    b.raf(); // ...and re-enqueuing it is a no-op
    s.dispose(); // ...and the whole loop is dead
    h.tick();
    expect(log).toEqual([]);

    // Further enqueues after scheduler dispose schedule nothing.
    const before = h.rafCalls();
    a.raf();
    expect(h.rafCalls()).toBe(before);
  });

  it('a callback that disposes another member mid-frame does not corrupt the frame', () => {
    const h = harness();
    const s = createFrameScheduler({ raf: h.raf, now: h.now });
    const log: string[] = [];
    const a = s.member();
    const b = s.member();
    const c = s.member();
    // All three are pending at frame start (snapshotted); a's callback disposes c mid-run. Because the
    // run loop walks the snapshot array (not the live member set), c's already-snapshotted callback still
    // runs this frame and the iteration can't be corrupted — no crash, no skip, no double-run.
    a.raf(() => {
      log.push('a');
      c.dispose();
    });
    b.raf(() => log.push('b'));
    c.raf(() => log.push('c'));
    h.tick();
    expect(log.sort()).toEqual(['a', 'b', 'c']);
    // c is gone now: re-enqueuing it is a no-op, so the next frame runs only a and b.
    log.length = 0;
    a.raf(() => log.push('a'));
    b.raf(() => log.push('b'));
    c.raf(() => log.push('c'));
    h.tick();
    expect(log.sort()).toEqual(['a', 'b']);
  });

  it('runs an off-parity-only pending cohort within two frames (one empty intermediate frame)', () => {
    const h = harness();
    const s = createFrameScheduler({
      raf: h.raf,
      now: h.now,
      budgetMs: 8,
      enterFrames: 2,
      exitFrames: 100,
    });
    const log: string[] = [];
    const a = recordingMember(s, h, 'a', log, 5); // cohort 0
    const b = recordingMember(s, h, 'b', log, 5); // cohort 1
    a.raf();
    b.raf();
    h.tick();
    a.raf();
    b.raf();
    h.tick(); // two over-budget frames ⇒ degraded
    expect(s.degraded).toBe(true);

    // Enqueue ONLY the cohort-1 member while the next frame's parity selects cohort 0: that frame runs
    // nothing, but b must not starve — it runs on the very next frame (≤2 frames).
    log.length = 0;
    b.raf();
    h.tick(); // empty frame (parity 0, b is cohort 1)
    expect(log).toEqual([]);
    h.tick(); // parity flips to 1 ⇒ b runs
    expect(log).toEqual(['b']);
  });

  it('uses the default rAF (setTimeout fallback) and clock when no injectors are given', () => {
    vi.useFakeTimers();
    try {
      const s = createFrameScheduler(); // no opts ⇒ default raf + default clock
      let ran = 0;
      const m = s.member();
      m.raf(() => {
        ran += 1;
      });
      expect(ran).toBe(0); // deferred, not synchronous
      vi.advanceTimersByTime(16); // the default rAF's setTimeout(…, 16) fallback
      expect(ran).toBe(1);
      s.dispose();
    } finally {
      vi.useRealTimers();
    }
  });
});
