/**
 * The option list behind the framework's "Move to window…" control (#119).
 *
 * A window has no name of its own. It has a saved key (`w-main` for the lock-granted main window, a
 * minted UUID for every other), bounds the browser may or may not report, and the panels it holds —
 * and only the last of those means anything to a user deciding where to send a panel. So a window is
 * named by what is IN it, which needs no new state and stays true as panels move between windows.
 *
 * Pure, and separated from the shell for that reason: this is a naming rule with edge cases (an
 * empty window, a window whose panels the app no longer declares, more panels than fit a label), and
 * every one of them is cheaper to pin here than to reproduce in a browser.
 */
import { MAIN_WINDOW_KEY } from './workspace-document.js';

import type { ChoiceOption } from '@soliscode/components';

/**
 * The pick that means "not an existing window".
 *
 * NUL-prefixed, which is this codebase's existing sentinel convention for an option that is not a
 * value (the truncation notice a §7 list appends is `\u0000truncated`). The pick is dispatched BY
 * VALUE, so a window whose runtime id could equal this would open a new window instead of receiving
 * the panel — and a NUL is not spellable in a UUID or a `w-` saved key.
 */
export const NEW_WINDOW_VALUE = '\u0000new-window';

/** How many panel titles a label names before it counts the rest. */
const NAMED_PANELS = 2;

/** What the control needs to know about one live window. */
export interface MoveTargetWindow {
  /** The runtime id the move transaction addresses. */
  windowId: string;
  /** The saved-window key — `w-main` is the one window that can say what it is. */
  savedKey: string;
  panelIds: readonly string[];
}

/**
 * The label for one window: the panels it holds, and the main window says so.
 *
 * A panel the app no longer declares contributes nothing rather than its raw id — an id is not a
 * name, and a menu that shows one is showing the reader plumbing they cannot act on.
 */
/**
 * Name a window by what it HOLDS — the only name a window has.
 *
 * Exported since ADR-0031: the link picker disambiguates two same-titled candidates by their window,
 * and re-implementing this rule there drifted from it within one MR (it dropped the `+N` tail, so two
 * windows whose first two panels matched produced the same suffix and the disambiguator stopped
 * disambiguating). One rule, two callers.
 */
export function windowLabelFor(
  window: MoveTargetWindow,
  titleOf: (panelId: string) => string | undefined
): string {
  const titles = window.panelIds
    .map(titleOf)
    .filter((title): title is string => title !== undefined && title !== '');
  const named = titles.slice(0, NAMED_PANELS).join(', ');
  const rest = titles.length - NAMED_PANELS;
  const panels = rest > 0 ? `${named} +${String(rest)}` : named;
  const isMain = window.savedKey === MAIN_WINDOW_KEY;
  if (panels === '') {
    return isMain ? 'Main window' : 'Empty window';
  }
  return isMain ? `Main window — ${panels}` : panels;
}

/**
 * Every window this panel can be sent to, in the order they are offered.
 *
 * The trailing **New window…** is what makes the control self-sufficient: with no other window open
 * the list is not empty (which §7 would treat as "no choices here" and disable), and a keyboard user
 * gets the same two destinations a pointer user has — the tab's pop-out button being the pointer
 * shortcut for this last entry.
 *
 * `windows` is the live registry mirror, which holds OTHER windows only, so this window is excluded
 * by construction rather than by a filter that could go stale.
 */
export function moveTargetOptions(
  windows: readonly MoveTargetWindow[],
  titleOf: (panelId: string) => string | undefined
): ChoiceOption[] {
  // ORDERED, because the mirror is not: its entries arrive in peer-announcement order, which differs
  // between sessions and reshuffles as windows come and go. A destination list whose rows move
  // between openings invites the mis-pick this control exists to make easy. Main window first — it is
  // the one every session has and the one most moves are headed for — then by label.
  const targets = windows
    .map((window) => ({
      value: window.windowId,
      label: windowLabelFor(window, titleOf),
      main: window.savedKey === MAIN_WINDOW_KEY,
    }))
    .sort((a, b) => (a.main === b.main ? a.label.localeCompare(b.label) : a.main ? -1 : 1))
    .map(({ value, label }) => ({ value, label }));
  return [
    ...targets,
    { value: NEW_WINDOW_VALUE, label: 'New window…', separatorBefore: targets.length > 0 },
  ];
}
