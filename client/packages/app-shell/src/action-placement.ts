/**
 * Where a scoped action surfaces in a toolbar surface (ADR-0019 Phase B; the panel-header + view-toolbar
 * overflow menu, #70). The rules are shared here so the two surfaces can't drift (the row/context menu
 * keeps its own predicate — `showsInRowMenu` — because its default-home semantics differ).
 *
 * A surface splits its members into two slots: `inline` toolbar buttons and an `overflow` menu. Per the
 * component spec (actions-framework.md), `primary` actions render inline and the rest fall to the overflow.
 */
import type { ActionModel, ActionScope } from './interpreter.js';

/** A resolved action tagged with the scope it was declared at (from `ActionRegistry.resolveWithScope`). */
export interface ScopedAction {
  action: ActionModel;
  scope: ActionScope['kind'];
}

/** Where an action lands in a toolbar surface: an inline button, the overflow menu, or nowhere. */
export type ToolbarSlot = 'inline' | 'overflow' | 'hidden';

/** The placements the framework understands. An UNKNOWN placement (a metadata typo the interpreter keeps
 *  verbatim) fails closed — hidden — rather than defaulting into a surface. */
const KNOWN_PLACEMENTS = new Set(['toolbar', 'overflow', 'menu', 'context', 'row-inline']);

/** Placements bound to some OTHER surface (a menu path, a row/context menu) — never a toolbar surface. */
const OTHER_SURFACE_PLACEMENTS = new Set(['menu', 'context', 'row-inline']);

/**
 * Which slot an action occupies in a toolbar surface (the view toolbar, or the panel header) whose own
 * scope is `ownScope`. The rules, in order:
 *  - an unknown `placement` (a metadata typo) → `hidden` (fail closed, never guess a surface);
 *  - a `menuLocation`, or a `placement` bound to another surface (`menu`/`context`/`row-inline`) → `hidden`;
 *  - membership: an action declared **at** this scope is a member; an **inherited** (broader-scope) action
 *    is a member ONLY when it opts in with a toolbar-surface placement (`toolbar` or `overflow`), so a
 *    global menu action doesn't leak into every panel header and view toolbar;
 *  - slot among members: an explicit `placement` wins (`toolbar` → inline, `overflow` → overflow);
 *    otherwise `primary` promotes to an inline button and the rest fall to the overflow menu.
 *
 * From metadataVersion 1.9 (`pinModel`) the last two rules are replaced by the pin model: an inherited
 * action opts in through `toolbars`, and the inline/overflow split is the user's pin list rather than a
 * declared flag. The overflow menu itself STAYS — it is the own-scope default home, and slice 3 is what
 * retires it, once per-surface menus exist to take over. Deleting it here would have stranded every
 * own-scope action that declared nothing.
 */
export function toolbarSlot(
  { action, scope }: ScopedAction,
  ownScope: 'panel' | 'view'
): ToolbarSlot {
  const placement = action.placement;
  if (placement !== undefined && !KNOWN_PLACEMENTS.has(placement)) {
    return 'hidden'; // an unrecognized placement — never surface it on a guess
  }
  if (action.menuLocation !== undefined && action.pinModel !== true) {
    // =<1.8 ONLY. `menuLocation` used to mean "this belongs to a menu, so not to a toolbar", which
    // §5 makes untenable: from 1.9 the field is required on EVERY action, so keeping this rule would
    // make every action unpinnable — a rule that is defensible alone and fatal beside the next slice.
    // From 1.9 `menuLocation` says where an action sits IN a menu and bars it from nothing.
    return 'hidden';
  }
  if (action.pinModel === true) {
    // 1.9 (ADR-0029 §6). Membership is the same question as before — own-scope, or an inherited action
    // that opted in — but the opt-in is now a `toolbars` entry for THIS container, which is also how an
    // action becomes pinnable. The slot is not decided here: every member's default home is the
    // overflow, and the surface promotes to `inline` whatever the effective pin list names, in pin
    // order. Keeping that out of this predicate is what lets it stay pure and shared.
    const container = ownScope === 'panel' ? 'panel-header' : 'view-toolbar';
    if (action.toolbars?.[container] !== undefined) {
      // An EXPLICIT `toolbars` entry wins over any other-surface placement. `placement` names one
      // surface an action also appears on; `toolbars` names this one, and they are orthogonal — so
      // `placement: "menu"` plus `toolbars` must mean both, not neither. Ordering this after the
      // OTHER_SURFACE check (as the =<1.8 path still does) made the new field silently inert for
      // exactly the actions §5 is about to require `menuLocation` on.
      return 'overflow';
    }
    if (placement !== undefined && OTHER_SURFACE_PLACEMENTS.has(placement)) {
      return 'hidden'; // belongs to a menu / row / context surface, and asked for no toolbar
    }
    return scope === ownScope ? 'overflow' : 'hidden';
  }
  if (placement !== undefined && OTHER_SURFACE_PLACEMENTS.has(placement)) {
    return 'hidden'; // belongs to a menu / row / context surface
  }
  const isMember = scope === ownScope || placement === 'toolbar' || placement === 'overflow';
  if (!isMember) {
    return 'hidden'; // an inherited action that didn't opt into this surface
  }
  if (placement === 'toolbar') {
    return 'inline';
  }
  if (placement === 'overflow') {
    return 'overflow';
  }
  return action.primary === true ? 'inline' : 'overflow';
}
