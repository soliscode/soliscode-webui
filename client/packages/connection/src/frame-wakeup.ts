/**
 * One scheduled wake-up that cannot be lost (#130, #168).
 *
 * Every render scheduler in the client has the same shape: a `scheduled` latch set when work arrives,
 * a `requestAnimationFrame` to do the work, and the frame callback as the ONLY thing that clears the
 * latch. That is a bet that the environment always delivers a frame — and when it does not, the
 * scheduler is not merely late, it is **permanently disabled**: every later request sees the latch and
 * returns, while data keeps arriving and nothing repaints.
 *
 * That bet loses. Measured in the demo-system e2e suite, in the failing iteration of a chart the
 * server was feeding normally: the pie's scheduler **armed once and never fired**, then dropped 41
 * subsequent requests over 20 seconds (`scheduled=true, disposed=false`), while the gauge chart on the
 * same page armed and flushed 42 times. Deltas arrived at the window throughout — server, worker and
 * connection layers were all healthy. That is the whole of #130's "frozen subscription" and #168's
 * wandering single-spec failures: not a data-plane stall at all, a lost frame.
 *
 * So the wake-up rides a timer as well as the frame, and whichever arrives first does the work once.
 * The frame remains the fast path — a healthy rAF lands in ~16ms and the timer never fires — and the
 * timer bounds the damage of a lost one to {@link FRAME_FALLBACK_MS} instead of forever.
 *
 * The panel store already learned half of this lesson the expensive way (#79: a leftover
 * `scheduled = true` across a readopt made `schedule()` a permanent no-op). This is the other half:
 * the latch can also be stranded with nothing at all wrong with the code that set it.
 */

/**
 * How long to wait for a frame before doing the work anyway.
 *
 * Well past a healthy frame (~16ms at 60Hz) so a normal rAF always wins and the "at most one paint per
 * frame" property is untouched; short enough that a lost frame is a quarter-second stutter rather than
 * a dead panel. It deliberately applies even when the page is hidden: a hidden page's rAF is suspended
 * by design, but the evidence above is precisely that a pending callback cannot be relied on to arrive
 * when rendering resumes — and a `setOption` on a hidden page is cheap.
 */
export const FRAME_FALLBACK_MS = 250;

/** Schedules on a frame; a timer covers the frame that never comes. */
export type Raf = (cb: () => void) => void;

/**
 * Run `work` on the next animation frame, or after {@link FRAME_FALLBACK_MS}, whichever comes first —
 * exactly once. Returns a cancel that guarantees `work` will not run afterwards.
 */
export function onNextFrame(
  raf: Raf,
  work: () => void,
  fallbackMs = FRAME_FALLBACK_MS
): () => void {
  let done = false;
  let timer: ReturnType<typeof setTimeout> | undefined = setTimeout(() => {
    timer = undefined;
    run();
  }, fallbackMs);
  const run = (): void => {
    if (done) {
      return;
    }
    done = true;
    if (timer !== undefined) {
      clearTimeout(timer);
      timer = undefined;
    }
    work();
  };
  raf(run);
  return (): void => {
    done = true;
    if (timer !== undefined) {
      clearTimeout(timer);
      timer = undefined;
    }
  };
}
