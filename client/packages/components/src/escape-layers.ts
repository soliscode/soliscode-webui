/**
 * Who owns the next Escape, when dismissables nest (ADR-0029 §7's "cancel", #152).
 *
 * A submenu inside a menu inside a popup all want Escape, innermost first. The obvious fix —
 * the inner one listening on `document` in the capture phase and stopping the event — **cannot
 * work**, and this module exists because that was tried:
 *
 *   - `stopPropagation` does not stop other listeners on the SAME target, only on other nodes;
 *   - `stopImmediatePropagation` does, but only for listeners registered AFTER it — and a host
 *     registers when its menu opens, which is necessarily before the submenu inside it opens.
 *
 * So the innermost layer cannot win by listening harder. It wins by being asked. A host consults
 * the stack before acting; if an inner layer claims the key, the host does nothing.
 */

/** The innermost-last stack of open dismissables. */
const layers: (() => void)[] = [];

/**
 * Register a layer for as long as it is open. The returned disposer must run on close — a layer
 * left on the stack swallows every later Escape, which is worse than the bug this fixes.
 */
export function pushEscapeLayer(close: () => void): () => void {
  layers.push(close);
  return () => {
    const at = layers.lastIndexOf(close);
    if (at >= 0) {
      layers.splice(at, 1);
    }
  };
}

/**
 * Give Escape to the innermost layer, if there is one.
 *
 * @returns whether a layer handled it — a host that gets `true` must leave the event alone, because
 *     something nested inside it just closed and the user's Escape has been spent.
 */
export function claimEscape(): boolean {
  const innermost = layers.pop();
  if (innermost === undefined) {
    return false;
  }
  innermost();
  return true;
}
