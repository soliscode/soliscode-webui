/**
 * The `window` dialog presentation's plumbing (ADR-0022 §8; dialogs.md §Host + presentations):
 * the `#swpDialog=<id>` boot directive a detached dialog window mounts from, the stable window
 * name that gives one detached instance per dialog id (named-target reuse is the reliable focus
 * path), and the window-channel payloads — focus assist, the dialog window's liveness ping/pong
 * (a dialog window must not outlive the last non-dialog window), and the re-present handoff when
 * the user switches a detached dialog back to an in-page presentation. Pure data + parsing, like
 * window-move.ts; the orchestration lives in the shell and the dialog-window root.
 */
import { DIALOG_PRESENTATIONS, type DialogPresentation } from './interpreter.js';

/** Parse `location.hash`; the dialog id when the window booted as a detached dialog, else null. */
export function readDialogDirective(hash: string): string | null {
  const params = new URLSearchParams(hash.startsWith('#') ? hash.slice(1) : hash);
  const id = params.get('swpDialog');
  return id !== null && id !== '' ? id : null;
}

/** Build the `#` fragment for the detached dialog window's URL. */
export function dialogDirectiveHash(dialogId: string): string {
  return `#${new URLSearchParams({ swpDialog: dialogId }).toString()}`;
}

/**
 * The stable window name for a dialog id: `sc-dialog-<id>` scoped by the workspace fence
 * (`appId:workspaceId`), so a re-open from ANY window of this app+workspace targets and reuses
 * the existing instance, and same-origin windows of another app/workspace never collide.
 */
export function dialogWindowName(dialogId: string, scope: string): string {
  return `sc-dialog-${dialogId}:${scope}`;
}

/**
 * The popup-block fallback (dialogs.md): the first non-`window` entry of the effective set in
 * CANONICAL order. Validation guarantees at least one exists; `floating` is the last-resort
 * defensive answer if a hand-crafted set somehow reaches here window-only.
 */
export function windowFallback(options: readonly DialogPresentation[]): DialogPresentation {
  return DIALOG_PRESENTATIONS.find((p) => p !== 'window' && options.includes(p)) ?? 'floating';
}

/**
 * Dialog-window traffic on the broadcast window channel. Every payload carries the same
 * `appId:workspaceId` scope fence as all window-broadcast traffic:
 *  - `focus` — best-effort raise assist for an existing detached instance (named-target reuse is
 *    the reliable path; this covers browsers that ignore programmatic focus on the proxy).
 *  - `ping`/`pong` — the detached window's liveness probe: it pings; any main (non-dialog) shell
 *    pongs; a ping drought means the last non-dialog window is gone and the dialog self-closes
 *    (it never counts for the T11 last-window prompt). The pong carries `owns` — the responding
 *    window's tracked dialog ids — so the detached window learns which window launched it (the
 *    most recent responder that owns it wins; a boot-time focus broadcast fires before the child
 *    can listen, so ownership must ride the steady-state channel).
 *  - `represent` — the detached window's switcher chose an in-page presentation: sent
 *    point-to-point to the known launcher (a single adopter — a broadcast would open one in-page
 *    copy PER window that ever reused the popup), broadcast only as a no-launcher fallback; the
 *    adopter persists the choice and re-opens the dialog locally; the detached window closes
 *    itself.
 */
export type DialogWindowPayload =
  | { swpDialog: 'focus'; scope: string; id: string }
  | { swpDialog: 'ping'; scope: string; id: string }
  | { swpDialog: 'pong'; scope: string; owns: string[] }
  | { swpDialog: 'represent'; scope: string; id: string; presentation: DialogPresentation };

/** Parse a windowMessage payload as {@link DialogWindowPayload}; null for anything else. */
export function parseDialogWindowPayload(payload: unknown): DialogWindowPayload | null {
  if (typeof payload !== 'object' || payload === null) {
    return null;
  }
  // Validate structurally from `unknown` — the payload crossed a window boundary (window-move.ts).
  const record = payload as Partial<DialogWindowPayload> & { id?: unknown; presentation?: unknown };
  if (typeof record.scope !== 'string') {
    return null;
  }
  if (record.swpDialog === 'pong') {
    const owns: unknown = (payload as { owns?: unknown }).owns;
    if (!Array.isArray(owns) || owns.some((entry) => typeof entry !== 'string')) {
      return null;
    }
    return { swpDialog: 'pong', scope: record.scope, owns: owns as string[] };
  }
  if (typeof record.id !== 'string') {
    return null;
  }
  if (record.swpDialog === 'focus' || record.swpDialog === 'ping') {
    return { swpDialog: record.swpDialog, scope: record.scope, id: record.id };
  }
  if (
    record.swpDialog === 'represent' &&
    typeof record.presentation === 'string' &&
    (DIALOG_PRESENTATIONS as readonly string[]).includes(record.presentation)
  ) {
    return {
      swpDialog: 'represent',
      scope: record.scope,
      id: record.id,
      presentation: record.presentation,
    };
  }
  return null;
}

/**
 * Pick the represent-handoff target: the most recently seen owner still within the liveness
 * window. A stale entry (its window stopped ponging — likely closed; `sendToWindow` to a dead
 * id is a SILENT drop) must not swallow the handoff — the caller broadcasts instead.
 */
export function pickFreshOwner(owners: ReadonlyMap<string, number>, now: number): string | null {
  let best: string | null = null;
  let bestAt = -Infinity;
  for (const [windowId, seenAt] of owners) {
    // >= so an equal-timestamp tie goes to the LATER-seen entry (Map iteration is insertion
    // order, i.e. chronological for distinct windows) — two stamps can share a millisecond.
    if (now - seenAt <= DIALOG_PONG_TIMEOUT_MS && seenAt >= bestAt) {
      best = windowId;
      bestAt = seenAt;
    }
  }
  return best;
}

/** How often a detached dialog window announces liveness pings. */
export const DIALOG_PING_INTERVAL_MS = 5_000;
/** No pong for this long ⇒ the last non-dialog window is gone; the dialog self-closes. */
export const DIALOG_PONG_TIMEOUT_MS = 12_000;
/** How often the launcher polls its detached windows for a user-initiated close. */
export const DIALOG_WINDOW_POLL_MS = 1_000;
