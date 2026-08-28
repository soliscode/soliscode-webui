/**
 * The innermost dismissable owns Escape (#152).
 *
 * This exists because two earlier attempts tried to win the event instead of claiming it, and both
 * were wrong in ways that looked right: `stopPropagation` does not stop other listeners on the same
 * target, and `stopImmediatePropagation` only stops ones registered AFTER it — while a host always
 * registers before the submenu inside it.
 */
import { describe, expect, it, vi } from 'vitest';

import { claimEscape, pushEscapeLayer } from './escape-layers.js';

describe('escape layers', () => {
  it('reports no claim when nothing is open, so a host acts normally', () => {
    expect(claimEscape()).toBe(false);
  });

  it('gives the key to the INNERMOST layer, once', () => {
    const outer = vi.fn();
    const inner = vi.fn();
    const dropOuter = pushEscapeLayer(outer);
    const dropInner = pushEscapeLayer(inner);

    expect(claimEscape()).toBe(true);
    expect(inner).toHaveBeenCalledTimes(1);
    expect(outer).not.toHaveBeenCalled();

    // The claimed layer is spent; the next Escape reaches the one outside it.
    expect(claimEscape()).toBe(true);
    expect(outer).toHaveBeenCalledTimes(1);
    dropOuter();
    dropInner();
  });

  it('a disposed layer never claims — a stale one would swallow every later Escape', () => {
    const closed = vi.fn();
    const drop = pushEscapeLayer(closed);
    drop();
    expect(claimEscape()).toBe(false);
    expect(closed).not.toHaveBeenCalled();
  });

  it('disposes the right layer when they close out of order', () => {
    const a = vi.fn();
    const b = vi.fn();
    const dropA = pushEscapeLayer(a);
    pushEscapeLayer(b);
    dropA(); // the OUTER one closed first — b must still be the claimant
    expect(claimEscape()).toBe(true);
    expect(b).toHaveBeenCalledTimes(1);
    expect(a).not.toHaveBeenCalled();
  });
});
