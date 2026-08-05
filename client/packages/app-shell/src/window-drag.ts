/**
 * Cross-window tab drag (layout-manager.md §Cross-window tab DRAG; #102): the payload vocabulary
 * riding `windowBroadcast` (start/end intent) and `windowSend` (the drop request). All payloads
 * are scope-fenced and correlated by a per-drag `dragId` nonce; window identities come ONLY from
 * the host-stamped `fromWindowId` at delivery, never from payload content. The drop itself is
 * executed by the SOURCE as the existing `movePanelToWindow` transaction — this module is pure
 * vocabulary + parsing (the window-move.ts pattern).
 */

export type DragPayload =
  /**
   * A native-DragEvent panel drag began in the sending window (broadcast). `beat` marks a
   * heartbeat RE-broadcast of the same start (lease renewal) — never a new drag: a beat can
   * renew or fill an overlay slot, but a delayed beat from an older drag must never replace a
   * newer drag's overlay (see {@link overlayDecision}).
   */
  | { swpDrag: 'start'; scope: string; dragId: string; panelId: string; beat: boolean }
  /** The drag ended — drop or cancel (broadcast; UI cleanup only, never correctness). */
  | { swpDrag: 'end'; scope: string; dragId: string }
  /** A drop landed on the sending window's overlay (point-to-point to the SOURCE). */
  | { swpDrag: 'drop'; scope: string; dragId: string; panelId: string };

/** Parse a windowMessage payload as drag traffic for THIS scope; null for anything else. */
export function parseDragPayload(payload: unknown, scope: string): DragPayload | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  const record = payload as Record<string, unknown>;
  if (record['scope'] !== scope || typeof record['dragId'] !== 'string') {
    return null;
  }
  const dragId = record['dragId'];
  if (record['swpDrag'] === 'end') {
    return { swpDrag: 'end', scope, dragId };
  }
  if (record['swpDrag'] === 'start' && typeof record['panelId'] === 'string') {
    return {
      swpDrag: 'start',
      scope,
      dragId,
      panelId: record['panelId'],
      beat: record['beat'] === true,
    };
  }
  if (record['swpDrag'] === 'drop' && typeof record['panelId'] === 'string') {
    return { swpDrag: 'drop', scope, dragId, panelId: record['panelId'] };
  }
  return null;
}

/**
 * The single-overlay-slot arbitration (one overlay per window, representing exactly one drag):
 * a start for the drag ALREADY shown renews its lease; a FRESH start (user began a new drag —
 * latest wins) replaces whatever is shown; a heartbeat installs only into an EMPTY slot (a
 * window opened mid-drag still gets its overlay, and reinstating after a superseding drag ended
 * is safe — same-sender FIFO ordering means a beat can never trail its own `end`) but never
 * replaces a DIFFERENT drag's overlay (a delayed beat from an older drag must not retarget the
 * slot).
 */
export function overlayDecision(
  current: { sourceWindowId: string; dragId: string } | null,
  incoming: { sourceWindowId: string; dragId: string; beat: boolean }
): 'install' | 'renew' | 'ignore' {
  if (
    current !== null &&
    current.sourceWindowId === incoming.sourceWindowId &&
    current.dragId === incoming.dragId
  ) {
    return 'renew';
  }
  if (incoming.beat && current !== null) {
    return 'ignore';
  }
  return 'install';
}

/**
 * While the native drag lives the source re-broadcasts its `start` at this cadence (throttled
 * off the continuous native `drag` events), renewing the overlay lease below and re-checking
 * that the dragged panel is still hosted (a mid-drag close cancels the drag).
 */
export const DRAG_HEARTBEAT_MS = 5_000;

/**
 * The overlay lease: it expires this long after the last `start` (initial or heartbeat) —
 * `dragend` is the happy-path cleanup, never the only one (a crashed source, a missed pagehide,
 * an engine that never delivers dragend). Three missed heartbeats wide, so expiry means the
 * source is genuinely gone or stuck, never that a healthy drag ran long.
 */
export const DRAG_OVERLAY_TTL_MS = 15_000;

/**
 * A drop is still honoured this long after the source's native `dragend` — the drop message
 * from the target legitimately races the end broadcast (two independent channels).
 */
export const DROP_GRACE_MS = 1_500;

/**
 * A drop recorded while the native drag is STILL active (the drop message beat the local
 * `dragend`) executes after `dragend` — or after this fallback tick if dragend never fires —
 * so a Dockview tab is never closed while Dockview still owns the native drag cleanup.
 */
export const DROP_FALLBACK_MS = 250;
