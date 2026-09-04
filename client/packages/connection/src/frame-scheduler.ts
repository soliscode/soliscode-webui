import { onNextFrame } from './frame-wakeup.js';
/**
 * FrameScheduler: the single shared per-window animation-frame loop (data-layer.md §"rAF flush
 * scheduler", issue #22). Every visible {@link PanelStore} and every chart paint registers as a
 * **member**; the scheduler owns ONE `requestAnimationFrame` and drives all members' per-frame work
 * from it, instead of each store/chart self-scheduling an independent rAF (which left N panels racing
 * N–2N uncoordinated callbacks per frame with no shared budget).
 *
 * Degradation (D2/L6): it times its own per-frame work; over `budgetMs` for `enterFrames` consecutive
 * frames it sheds load by splitting members into two balanced **cohorts** and running alternate cohorts
 * per frame — each member's cadence halves (input latency preserved, L3) but per-frame work is bounded,
 * so a pathological panel count never freezes the window (cadence floor ≫ the L6 ≥5/s peak: each cohort
 * still runs ~30/s at 60fps). It restores via a full-work **probe** frame that genuinely comes in under
 * budget (see {@link createFrameScheduler}), not by mistaking a half-work frame for recovery.
 *
 * This is the **window FrameScheduler**, distinct from a chart's own **FlushScheduler**
 * (`createFlushScheduler`, @soliscode/components) which coalesces one chart's `setOption` per frame and
 * rides this scheduler via a member's `raf`. The data layer ships as `@soliscode/connection` (the
 * doc's "@soliscode/data"); this lives beside {@link PanelStore} so both it and charts can reach it.
 *
 * Pure and host-agnostic: the rAF and the clock are injectable, so the cohort/recovery state machine
 * unit-tests deterministically with a fake frame clock (data-layer.md testing notes).
 */

/** A request-animation-frame-shaped callback scheduler (one tick). Matches `PanelStore`'s constructor. */
export type Raf = (cb: () => void) => void;

/** A monotonic millisecond clock for measuring per-frame work (injectable for tests). */
export type Clock = () => number;

/** One registered participant in the shared frame loop (a store flush, or a chart paint). */
export interface FrameMember {
  /**
   * rAF adapter: schedule this member's callback for the next eligible frame. Coalesces last-wins per
   * member per frame — safe because every caller (PanelStore.schedule, createFlushScheduler.request)
   * already self-guards to ≤1 call per frame, so a member never has two distinct pending callbacks.
   */
  readonly raf: Raf;
  /** Unregister: drop this member from cohort accounting and discard any pending callback. */
  dispose(): void;
}

export interface FrameScheduler {
  /**
   * Register a cohort member; returns its {@link FrameMember}. One member per independent per-frame
   * task: a table/grid uses one (its store flush); a chart uses two stable members (its store flush +
   * its paint) regardless of how many series its `seriesKey` fan-out churns — feeds come and go inside
   * the one store, never as scheduler members. New members join the smaller cohort so the split stays
   * balanced (±1) across churn, preserving the "half the work" degradation guarantee.
   */
  member(): FrameMember;
  /** True while shedding load by alternating cohorts (observability / tests). */
  readonly degraded: boolean;
  /** Stop the loop, drop all members and pending work; a frame already queued becomes a no-op. */
  dispose(): void;
}

const defaultRaf: Raf = (cb) => {
  if (typeof requestAnimationFrame === 'function') {
    requestAnimationFrame(() => {
      cb();
    });
  } else {
    setTimeout(cb, 16);
  }
};

const defaultClock: Clock = () =>
  typeof performance !== 'undefined' && typeof performance.now === 'function'
    ? performance.now()
    : Date.now();

/** Per-frame work budget (ms). Measures only member callbacks' wall time (LoAF is a follow-up — jsdom
 *  has no Long-Animation-Frame API), so it under-counts real frame cost: a conservative ~half-frame. */
const DEFAULT_BUDGET_MS = 8;
/** Consecutive over-budget frames before entering degraded (cohort-split) mode. */
const DEFAULT_ENTER_FRAMES = 3;
/** Frames between full-work recovery probes while degraded (also the probe cadence). */
const DEFAULT_EXIT_FRAMES = 12;

interface Member {
  cohort: 0 | 1;
  pending: (() => void) | null;
}

export interface FrameSchedulerOptions {
  /** Injected rAF (tests pass a fake frame clock); defaults to `requestAnimationFrame`. */
  raf?: Raf;
  /** Injected monotonic clock; defaults to `performance.now()`. */
  now?: Clock;
  /** Per-frame work budget in ms (default 8). */
  budgetMs?: number;
  /** Consecutive over-budget frames before degrading (default 3). */
  enterFrames?: number;
  /** Frames between recovery probes while degraded (default 12). */
  exitFrames?: number;
}

/**
 * Create the shared window scheduler. The degradation state machine:
 *
 * - **Healthy** — every frame runs ALL pending members. `dur > budgetMs` for `enterFrames` consecutive
 *   frames ⇒ degrade.
 * - **Degraded** — each frame runs only the cohort matching the frame's parity (the other cohort's
 *   pending work carries to the next frame, so a pending cohort always runs within ≤2 frames — no
 *   starvation). Every `exitFrames`-th frame is instead a **probe**: it runs ALL pending (full work)
 *   and measures it; under budget ⇒ genuinely recovered, restore healthy. This avoids the trap of
 *   reading a half-work frame as "under budget" and exiting prematurely — recovery is proven against
 *   real full-work cost. The cost is one fuller frame per `exitFrames` while overload persists, which
 *   is bounded and only happens while already degraded.
 */
export function createFrameScheduler(opts: FrameSchedulerOptions = {}): FrameScheduler {
  const raf = opts.raf ?? defaultRaf;
  const now = opts.now ?? defaultClock;
  const budgetMs = opts.budgetMs ?? DEFAULT_BUDGET_MS;
  const enterFrames = opts.enterFrames ?? DEFAULT_ENTER_FRAMES;
  const exitFrames = opts.exitFrames ?? DEFAULT_EXIT_FRAMES;

  const members = new Set<Member>();
  const cohortSizes: [number, number] = [0, 0];
  let frameCounter = 0;
  let degraded = false;
  let overStreak = 0;
  let sinceProbe = 0;
  let scheduled = false;
  let disposed = false;
  /** Cancels the pending frame/timer pair (dispose must not leave a wake-up armed). */
  let cancelWake: (() => void) | undefined;

  const hasPending = (): boolean => {
    for (const m of members) {
      if (m.pending !== null) {
        return true;
      }
    }
    return false;
  };

  const ensureFrame = (): void => {
    if (scheduled || disposed) {
      return;
    }
    scheduled = true;
    // A frame OR a timer (#130/#168). This scheduler is SHARED by every member, so a frame that never
    // arrives does not stall one panel — it strands all of them at once, which is what a run that
    // "took down three data-dependent tests" actually was. `runFrame` clears the latch either way.
    cancelWake = onNextFrame(raf, runFrame);
  };

  function runFrame(): void {
    scheduled = false;
    if (disposed) {
      return;
    }
    const isProbe = degraded && sinceProbe >= exitFrames;
    const runAll = !degraded || isProbe;
    const parity = frameCounter % 2;

    // Snapshot-then-run: pick this frame's callbacks and clear each member's pending slot BEFORE
    // invoking any of them. A callback that re-enqueues (e.g. a store flush's notify drives the chart's
    // requestPaint synchronously) thus lands in `pending` for a FUTURE frame — it can't run twice this
    // frame, and the post-drain `hasPending` check reschedules it. (Re-entrancy hazard, design review.)
    const cbs: (() => void)[] = [];
    for (const m of members) {
      if (m.pending !== null && (runAll || m.cohort === parity)) {
        cbs.push(m.pending);
        m.pending = null;
      }
    }

    const start = now();
    for (const cb of cbs) {
      cb();
    }
    const over = now() - start > budgetMs;
    frameCounter += 1;

    if (!degraded) {
      overStreak = over ? overStreak + 1 : 0;
      if (overStreak >= enterFrames) {
        degraded = true;
        overStreak = 0;
        sinceProbe = 0;
      }
    } else if (isProbe) {
      // A full-work probe: under budget ⇒ recovery is real (measured against full cost, not half).
      sinceProbe = 0;
      if (!over) {
        degraded = false;
      }
    } else {
      sinceProbe += 1;
    }

    if (hasPending()) {
      ensureFrame();
    }
  }

  return {
    member(): FrameMember {
      // Join the smaller cohort so the split stays balanced as members come and go (protects the
      // "degraded frame does ~half the work" guarantee, hence the ≥5/s cadence floor, under churn).
      const cohort: 0 | 1 = cohortSizes[0] <= cohortSizes[1] ? 0 : 1;
      cohortSizes[cohort] += 1;
      const m: Member = { cohort, pending: null };
      members.add(m);
      return {
        raf: (cb) => {
          if (disposed || !members.has(m)) {
            return;
          }
          m.pending = cb;
          ensureFrame();
        },
        dispose: () => {
          if (!members.delete(m)) {
            return;
          }
          cohortSizes[m.cohort] -= 1;
        },
      };
    },
    get degraded(): boolean {
      return degraded;
    },
    dispose(): void {
      disposed = true;
      cancelWake?.();
      cancelWake = undefined;
      members.clear();
      cohortSizes[0] = 0;
      cohortSizes[1] = 0;
    },
  };
}
