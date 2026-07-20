/**
 * Where a scoped action is allowed to surface (ADR-0019 Phase B). Each surface asks whether an action
 * from the inherited-union belongs to it; the rules are shared here so the panel-header and view-toolbar
 * surfaces can't drift apart (the row/context menu keeps its own predicate — `showsInRowMenu` — because
 * its default-home semantics differ).
 */
import type { ActionModel, ActionScope } from './interpreter.js';

/** A resolved action tagged with the scope it was declared at (from `ActionRegistry.resolveWithScope`). */
export interface ScopedAction {
  action: ActionModel;
  scope: ActionScope['kind'];
}

/** Placements that belong to some OTHER surface (a menu path, a row/context menu, the overflow). */
const NON_TOOLBAR_PLACEMENTS = new Set(['menu', 'context', 'row-inline', 'overflow']);

/**
 * Whether an action shows in a toolbar surface (the view toolbar, or the panel header) whose own scope is
 * `ownScope`: a menu-path action never does; an action declared **at** that scope shows unless explicitly
 * placed elsewhere; an **inherited** (broader-scope) action shows ONLY when it opts in with
 * `placement: "toolbar"`, so a global menu action doesn't leak into every panel header and view toolbar.
 *
 * `placement: "overflow"` is filtered out rather than rendered inline — the overflow menu is deferred
 * (ADR-0019 2026-07-20 amendment), so an overflow-placed action stays unrendered until it lands.
 */
export function showsInToolbar(
  { action, scope }: ScopedAction,
  ownScope: 'panel' | 'view'
): boolean {
  const placement = action.placement;
  if (placement !== undefined && NON_TOOLBAR_PLACEMENTS.has(placement)) {
    return false;
  }
  if (action.menuLocation !== undefined) {
    return false; // destined for a menu path, not a toolbar
  }
  return scope === ownScope
    ? placement === undefined || placement === 'toolbar'
    : placement === 'toolbar';
}
