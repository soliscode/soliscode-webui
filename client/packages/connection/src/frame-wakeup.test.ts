/**
 * The wake-up that cannot be lost (#130, #168).
 *
 * These tests are written against the failure that was actually measured, not against the API: a
 * scheduler armed once, its frame never arrived, and it spent the next twenty seconds refusing every
 * request while its data kept coming. The property that matters is therefore not "the timer works" but
 * "a lost frame costs a delay, never the scheduler".
 */
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';

import { FRAME_FALLBACK_MS, onNextFrame } from './frame-wakeup.js';

describe('onNextFrame', () => {
  beforeEach(() => {
    vi.useFakeTimers();
  });
  afterEach(() => {
    vi.useRealTimers();
  });

  it('runs the work when the frame never arrives', () => {
    const work = vi.fn();
    onNextFrame(() => undefined, work); // a raf that swallows its callback — the measured case
    expect(work).not.toHaveBeenCalled();
    vi.advanceTimersByTime(FRAME_FALLBACK_MS);
    expect(work).toHaveBeenCalledTimes(1);
  });

  it('runs the work on the frame, and the timer does not run it again', () => {
    const work = vi.fn();
    let frame: (() => void) | undefined;
    onNextFrame((cb) => {
      frame = cb;
    }, work);
    frame?.();
    expect(work).toHaveBeenCalledTimes(1);
    vi.advanceTimersByTime(FRAME_FALLBACK_MS * 4);
    expect(work).toHaveBeenCalledTimes(1); // the fallback is a safety net, not a second schedule
  });

  it('a late frame after the fallback does not run the work twice', () => {
    // The unhappy ordering: the timer gives up on the frame, and the frame arrives anyway.
    const work = vi.fn();
    let frame: (() => void) | undefined;
    onNextFrame((cb) => {
      frame = cb;
    }, work);
    vi.advanceTimersByTime(FRAME_FALLBACK_MS);
    expect(work).toHaveBeenCalledTimes(1);
    frame?.();
    expect(work).toHaveBeenCalledTimes(1);
  });

  it('cancel stops both the frame and the timer', () => {
    const work = vi.fn();
    let frame: (() => void) | undefined;
    const cancel = onNextFrame((cb) => {
      frame = cb;
    }, work);
    cancel();
    frame?.();
    vi.advanceTimersByTime(FRAME_FALLBACK_MS * 4);
    expect(work).not.toHaveBeenCalled();
  });

  it('leaves a healthy frame the fast path — the timer never fires first', () => {
    // The reason the fallback is well past a frame: a chart that paints on the timer instead of the
    // frame has lost the "at most one paint per frame" property the scheduler exists to provide.
    expect(FRAME_FALLBACK_MS).toBeGreaterThan(100);
  });
});
