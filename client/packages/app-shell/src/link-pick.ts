/**
 * Pick-on-screen mode for panel linking (ADR-0031 slice 5): press the link control, then CLICK the
 * panel to follow.
 *
 * The vocabulary and its arbitration are deliberately the cross-window tab drag's (#102–#104), not a
 * fresh design. The two modes are the same problem — a transient, viewport-covering, modal overlay
 * coordinated across windows over a fire-and-forget broadcast — and every piece of that protocol
 * exists because of a failure this one has too:
 *
 * - a **nonce**, so a late pick cannot complete a request that was already cancelled;
 * - a **lease** rather than a cleanup event, because a *killed* requester sends nothing and the
 *   window registry reports only graceful closes — without it, every other window is left wearing a
 *   click-eating overlay with no owner;
 * - a **heartbeat**, which is also what lets a window opened mid-pick join the mode;
 * - identity from the **host stamp**, never the payload.
 *
 * Pure vocabulary + parsing + policy, like `window-move.ts` and `window-drag.ts`: the shell executes.
 * The policy functions are pure on purpose — jsdom gives every element a 0×0 rect and implements no
 * hit testing at all, so a unit test driving the DOM call site would be testing a stub of our own
 * making. The DOM is read in one place in the shell; every decision it feeds is made here and tested
 * directly, and the measurement itself is covered by e2e.
 */

export type PickPayload =
  /**
   * A pick began in the sending window (broadcast). `beat` marks a heartbeat RE-broadcast of the
   * same pick — never a new one: a beat may fill an empty overlay slot, but a delayed beat from an
   * older pick must never replace a newer pick's overlay (see {@link pickOverlayDecision}).
   *
   * It carries the requesting panel's **id**, not its title: the receiver titles it from its own
   * catalog, because the metadata is the same everywhere and the drag already set that precedent
   * ("Titled from OUR catalog"). A title on the wire would be one more thing that can disagree.
   */
  | { swpPick: 'start'; scope: string; pickId: string; panelId: string; beat: boolean }
  /**
   * The pick ended (broadcast).
   *
   * **Authoritative, not merely cosmetic.** The requester honours an inbound `end` naming its own
   * live pick, because Escape and Cancel work in *any* window and a window that is not the
   * requester has no other way to stop the mode. A window-local dismissal would not even hold:
   * {@link pickOverlayDecision} installs a heartbeat into an empty slot, so an overlay dismissed
   * locally comes back within {@link PICK_HEARTBEAT_MS}.
   */
  | { swpPick: 'end'; scope: string; pickId: string }
  /**
   * A panel was clicked in the sending window (point-to-point, to the REQUESTER).
   *
   * It carries the chosen panel's **instance id**, which only that panel's own window can resolve —
   * so the reply is the answer rather than a request for one, and a dropped message loses the pick
   * rather than creating an edge naming a panel that never agreed to be one.
   */
  | { swpPick: 'picked'; scope: string; pickId: string; instanceId: string }
  /**
   * The requester's answer to a `picked` (point-to-point, back to the window that clicked).
   *
   * The window where the user clicked is the window whose user is waiting to hear something, and it
   * cannot evaluate most of the refusals itself: whether the target is the requesting panel, whether
   * it is already a source, and whether the requesting panel is even still there are all facts only
   * the requester holds. Without this the clicking user gets a cleared overlay and no idea whether
   * anything happened — the "silently doesn't link" failure the disabled-with-reason rule in the
   * candidate list exists to prevent, reintroduced on the other surface.
   */
  | {
      swpPick: 'ack';
      scope: string;
      pickId: string;
      outcome: 'linked' | 'refused';
      /** Why it was refused, in words a user can read. Absent on success. */
      reason?: string;
    };

/** Parse a windowMessage payload as pick traffic for THIS scope; null for anything else. */
export function parsePickPayload(payload: unknown, scope: string): PickPayload | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as Record<string, unknown>;
  if (
    record['scope'] !== scope ||
    typeof record['pickId'] !== 'string' ||
    record['pickId'] === ''
  ) {
    return null;
  }
  const pickId = record['pickId'];
  if (record['swpPick'] === 'end') {
    return { swpPick: 'end', scope, pickId };
  }
  if (record['swpPick'] === 'start' && typeof record['panelId'] === 'string') {
    return {
      swpPick: 'start',
      scope,
      pickId,
      panelId: record['panelId'],
      beat: record['beat'] === true,
    };
  }
  if (
    record['swpPick'] === 'picked' &&
    typeof record['instanceId'] === 'string' &&
    record['instanceId'] !== ''
  ) {
    return { swpPick: 'picked', scope, pickId, instanceId: record['instanceId'] };
  }
  if (record['swpPick'] === 'ack') {
    const outcome = record['outcome'];
    if (outcome !== 'linked' && outcome !== 'refused') {
      return null;
    }
    const reason = record['reason'];
    return {
      swpPick: 'ack',
      scope,
      pickId,
      outcome,
      ...(typeof reason === 'string' && reason !== '' ? { reason } : {}),
    };
  }
  return null;
}

/**
 * The single-overlay-slot arbitration — one overlay per window, representing exactly one pick.
 *
 * A start for the pick ALREADY shown renews its lease; a FRESH start replaces whatever is shown
 * (latest wins, which is also what supersedes an abandoned pick); a heartbeat installs only into an
 * EMPTY slot, so a window opened mid-pick still gets its overlay, but a delayed beat from an older
 * pick can never retarget a newer one's.
 *
 * The REQUESTER's own overlay goes through this same slot, stamped with its own window id — that is
 * what makes "a second pick supersedes this one" work in the window that started the first: the
 * requester sees the newcomer install over its own overlay and ends locally, instead of sitting in
 * pick mode, still heart-beating and still willing to accept a `picked`, behind someone else's
 * overlay.
 */
export function pickOverlayDecision(
  current: { sourceWindowId: string; pickId: string } | null,
  incoming: { sourceWindowId: string; pickId: string; beat: boolean }
): 'install' | 'renew' | 'ignore' {
  if (
    current !== null &&
    current.sourceWindowId === incoming.sourceWindowId &&
    current.pickId === incoming.pickId
  ) {
    return 'renew';
  }
  if (incoming.beat && current !== null) {
    return 'ignore';
  }
  return 'install';
}

/** One pickable surface and where it is on screen. */
export interface PickCandidate {
  panelId: string;
  rect: { left: number; top: number; right: number; bottom: number };
}

/**
 * Which panel a click at (`x`, `y`) landed on — by **geometry**, not by hit testing.
 *
 * That is not a stylistic choice. Pick mode makes the shell root `inert` so focus cannot wander into
 * covered content, and `inert` removes the whole subtree from `document.elementsFromPoint` — probed
 * in Chromium, where a stack of `[overlay, panel, root, BODY, HTML]` becomes `[overlay, BODY, HTML]`
 * the moment the root is inerted. So the two requirements are directly incompatible: an overlay that
 * protects focus cannot ask the browser what is underneath it. Measuring rectangles asks nothing of
 * the browser's hit testing and is unaffected.
 *
 * Two element families are candidates, because a user means both: a panel's **content**
 * (`data-sc-panel`) and a panel's **tab** (`data-sc-panel-tab`), which is not inside the content.
 * The tab matters more than it looks — it is the only surface a **background** panel has, and a
 * linking panel is keep-alive, so it is mounted and hidden rather than gone.
 *
 * The winner is the SMALLEST containing rectangle. A tab sits within its group's bounds and a nested
 * panel within its parent's, so "smallest" is "most specific" — the thing the user aimed at.
 *
 * An EXACT tie resolves to the LAST candidate. That is a defined outcome, not a meaningful one: the
 * caller passes DOM order, which is panel open order and says nothing about stacking. Nothing may
 * depend on which of two identical rects wins — the caller's job is to make sure two candidates the
 * user would distinguish never have identical rects in the first place.
 *
 * Which is why the caller must pass only surfaces that are actually ON SCREEN. Geometry cannot do
 * that job for it: a keep-mounted background panel is hidden with `visibility: hidden`, which
 * preserves its layout box, so its rect equals the rect of the panel in front of it; and a tab
 * scrolled out of an overflowing strip is clipped but still reports its full off-strip rect.
 */
export function pickTargetAt(
  x: number,
  y: number,
  candidates: readonly PickCandidate[]
): string | null {
  let best: PickCandidate | null = null;
  let bestArea = Number.POSITIVE_INFINITY;
  for (const candidate of candidates) {
    const { left, top, right, bottom } = candidate.rect;
    if (x < left || x > right || y < top || y > bottom) {
      continue;
    }
    // A degenerate rect belongs to no visible thing — `getBoundingClientRect` reports 0×0 for a
    // `display:none` element — and would otherwise win every comparison it entered.
    const area = (right - left) * (bottom - top);
    if (area <= 0) {
      continue;
    }
    if (area <= bestArea) {
      best = candidate;
      bestArea = area;
    }
  }
  return best?.panelId ?? null;
}

/** While a pick is live the requester re-broadcasts its `start` at this cadence, renewing the lease. */
export const PICK_HEARTBEAT_MS = 5_000;

/**
 * The overlay lease: it expires this long after the last `start` (initial or heartbeat).
 *
 * `end` is the happy-path cleanup, never the only one — a killed requester, a missed pagehide. Three
 * missed heartbeats wide, so expiry means the requester is genuinely gone or stuck, never that a
 * user took their time choosing. It is the BACKSTOP: a graceful window close is handled eagerly off
 * the registry's `windowClosed`, exactly as the drag does, so an ordinary close does not leave a
 * click-eating overlay up for fifteen seconds.
 */
export const PICK_OVERLAY_TTL_MS = 15_000;

/**
 * The sentinel the link control's list uses for "Pick on screen…".
 *
 * A NUL-prefixed value no instance id can collide with — the same convention the move control's
 * "New window…" entry uses, and for the same reason: the pick is dispatched BY VALUE, so a source
 * whose id happened to equal the sentinel would start a pick instead of being followed.
 *
 * There is deliberately no matching CANCEL sentinel. A list entry that cancels a pick would need
 * the dropdown opened, and the dropdown's trigger is in a panel header — which pick mode covers
 * with the overlay and makes `inert` in every window, its own included. Cancel is a control INSIDE
 * the overlay, because during a pick the overlay is the only interactive surface there is.
 */
export const PICK_ON_SCREEN_VALUE = '\0pick-on-screen';
