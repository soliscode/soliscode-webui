/**
 * The innermost dismissable owns Escape (#152).
 *
 * This exists because two earlier attempts tried to win the event instead of claiming it, and both
 * were wrong in ways that looked right: `stopPropagation` does not stop other listeners on the same
 * target, and `stopImmediatePropagation` only stops ones registered AFTER it — while a host always
 * registers before the submenu inside it.
 */
import { afterEach, describe, expect, it, vi } from 'vitest';

import { claimEscape, pushEscapeLayer } from './escape-layers.js';
import { plainOptions } from './labeled-action.js';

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

describe('the stack inverts if a layer re-registers while something inside it is open', () => {
  it('a dispose+push moves an OUTER layer above its own child — which is why deps must be stable', () => {
    // Not a bug in this module: it is the reason its callers may not re-push on every render. A
    // React effect that depends on a callback rebuilt each render disposes and re-pushes, and the
    // re-push lands last — i.e. "innermost" — above a child that is genuinely inside it.
    const closed: string[] = [];
    const disposeOuter = pushEscapeLayer(() => closed.push('outer'));
    const disposeInner = pushEscapeLayer(() => closed.push('inner'));

    // The outer layer re-registers (the shape a `[open, onClose]` dependency produces).
    disposeOuter();
    pushEscapeLayer(() => closed.push('outer'));

    claimEscape();
    // The child was owed this key and did not get it. `menu-nodes` therefore pushes with `[open]`
    // alone and reads its callback through a ref.
    expect(closed).toEqual(['outer']);
    disposeInner();
  });

  it('a stable registration gives the key to the innermost layer, however often the outer re-renders', () => {
    const closed: string[] = [];
    pushEscapeLayer(() => closed.push('outer'));
    pushEscapeLayer(() => closed.push('inner'));
    claimEscape();
    expect(closed).toEqual(['inner']);
    claimEscape();
    expect(closed).toEqual(['inner', 'outer']);
  });
});

// The stack is module state, so a test that leaves a layer on it makes the NEXT test's verdict
// depend on test order — and the failure looks exactly like the bug this module fixes (a stale layer
// swallowing Escape). Drained rather than reset through a production API that only tests would use.
afterEach(() => {
  while (claimEscape()) {
    /* drain */
  }
});

describe('the dismissables in this package participate (#152)', () => {
  it('a choice popup claims Escape, so a host consulting the stack yields to it', async () => {
    // The popup binds its own Escape to the list element, which only fires when focus is inside — but
    // a host listening on `document` in the CAPTURE phase runs first regardless. Without a claim the
    // host takes the key and closes the menu around this list instead of the list.
    const { openChoicePopup } = await import('./choice-popup.js');
    const anchor = document.createElement('button');
    document.body.appendChild(anchor);
    const onClose = vi.fn();
    openChoicePopup(anchor, { values: plainOptions(['A']), onSelect: () => undefined, onClose });

    expect(claimEscape()).toBe(true);
    expect(document.body.querySelector('.sc-choice-popup')).toBeNull();
    expect(onClose).toHaveBeenCalledTimes(1);
    document.body.replaceChildren();
  });

  it('releases its claim when it closes by another route, rather than swallowing later keys', async () => {
    // The module's own warning: a layer left on the stack eats every subsequent Escape. That fails
    // in a way that looks like the original bug, so it needs its own assertion.
    const { openChoicePopup } = await import('./choice-popup.js');
    const anchor = document.createElement('button');
    document.body.appendChild(anchor);
    const close = openChoicePopup(anchor, {
      values: plainOptions(['A']),
      onSelect: () => undefined,
    });
    close();
    expect(claimEscape()).toBe(false);
    document.body.replaceChildren();
  });
});
