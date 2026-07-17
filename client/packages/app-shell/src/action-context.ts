/**
 * The action-scope context + evaluation (ADR-0019 Phase B). A surface builds the {@link ScopeContext}
 * from its live runtime state (the app/panel/view ids, the current selection snapshot, and — at row
 * scope — the row), and asks {@link evaluateAction} whether each scoped action is visible + enabled. The
 * guards run through the `@soliscode/expr` evaluator, so a runtime error fails closed (hidden / disabled).
 *
 * B2 defines the context shape + evaluation; wiring live selection/row snapshots into the panel/view/row
 * surfaces is B3/B4.
 */
import type { ExprContext } from '@soliscode/expr';

import type { ActionModel, SelectionSpec } from './interpreter.js';

/** A view's current selection, as read by `selection.count` / `selection.keys` / `selection.rows` guards. */
export interface SelectionSnapshot {
  count: number;
  keys: string[];
  rows: Record<string, unknown>[];
}

export interface ScopeContextInput {
  appId: string;
  panelId?: string;
  viewId?: string;
  selection?: SelectionSnapshot;
  /** Row-scope only: the row's column values + its primary key. */
  row?: { columns: Record<string, unknown>; key: string };
}

/**
 * Build the expression context a guard evaluates against. `row.<col>` reads the row's columns; `row.key`
 * is the primary key — a real `key` column keeps its value (so no data is silently shadowed), and the
 * server validator rejects a `key` column in a row-action view (B5b), keeping `row.key` unambiguous.
 */
export function buildScopeContext(input: ScopeContextInput): ExprContext {
  const ctx: ExprContext = { app: { id: input.appId } };
  if (input.panelId !== undefined) {
    ctx['panel'] = { id: input.panelId };
  }
  if (input.viewId !== undefined) {
    ctx['view'] = { id: input.viewId };
  }
  if (input.selection !== undefined) {
    ctx['selection'] = input.selection;
  }
  if (input.row !== undefined) {
    const { columns, key } = input.row;
    ctx['row'] = 'key' in columns ? columns : { ...columns, key };
  }
  return ctx;
}

/** Whether a selection of `count` rows satisfies an action's `selection` requirement (undefined ⇒ always). */
export function selectionAllows(spec: SelectionSpec | undefined, count: number): boolean {
  if (spec === undefined) {
    return true;
  }
  if (count < 1) {
    return false; // any selection requirement needs at least one row
  }
  if (spec.mode === 'single' && count !== 1) {
    return false;
  }
  if (spec.min !== undefined && count < spec.min) {
    return false;
  }
  if (spec.max !== undefined && count > spec.max) {
    return false;
  }
  return true;
}

/**
 * Resolve an action's visibility + enablement against a context: `visibleWhen`/`enabledWhen` guards (a
 * missing guard defaults true; a runtime error fails closed to false), plus the `selection` requirement
 * factored into enablement when a selection snapshot is present.
 */
export function evaluateAction(
  action: ActionModel,
  ctx: ExprContext,
  selectionCount?: number
): { visible: boolean; enabled: boolean } {
  const visible = action.visibleWhen ? action.visibleWhen.bool(ctx) : true;
  const guardEnabled = action.enabledWhen ? action.enabledWhen.bool(ctx) : true;
  const selectionEnabled =
    selectionCount === undefined ? true : selectionAllows(action.selection, selectionCount);
  return { visible, enabled: guardEnabled && selectionEnabled };
}
