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
  /**
   * View scope only: can this view's data be re-read from its source right now (ADR-0035 slice 4d)?
   *
   * One derived boolean, computed from the LIVE model — the view is bound to a source table the
   * framework PULLS — so a table that changes mode under an open panel changes what its toolbar
   * offers. A guard over it is an affordance, not a permission: the server refuses a refresh it
   * should not serve whatever a client rendered.
   */
  viewRefreshable?: boolean;
  /** View scope only: a refresh this view asked for is still in flight (slice 4d). */
  viewRefreshing?: boolean;
  /**
   * View scope only: this view offers the server-side full-text search (#223).
   *
   * One derived boolean with one definition, like {@link viewRefreshable}: the view is a table that
   * declares `search`, has at least one searchable TEXT column, and is not hierarchical — exactly the
   * condition the table view already uses to render the search box. False means the control is ABSENT
   * rather than rendered-and-inert, which is the rule #119's guard and `view.refreshable` both follow.
   *
   * Needs no metadataVersion: every input already exists in the definition and the client already
   * reads them. `view.refreshable` cost 1.16 only because it needed the table's `mode`, which was new.
   */
  viewSearchable?: boolean;
  /**
   * View scope only: this view has columns the user can show, hide, reorder and pin (#230).
   *
   * One derived boolean with one definition, like its two neighbours: the view is a TABLE. That is the
   * whole condition — a chart or a gauge has no column model, and every table has one, including a
   * view that declares no columns at all (it falls back to the live schema). False means the control is
   * ABSENT rather than rendered-and-inert.
   *
   * Needs no metadataVersion of its own: the view's type is as old as views.
   */
  viewColumnsChoosable?: boolean;
  selection?: SelectionSnapshot;
  /** Row-scope only: the row's column values + its primary key. */
  row?: { columns: Record<string, unknown>; key: string };
}

/**
 * Build the expression context a guard evaluates against. `row.<col>` reads the row's columns; `row.key`
 * is **reserved** and always resolves to the row's primary key. A column literally named `key` is
 * therefore shadowed in the context — the server validator rejects any source column named `key`
 * (B5b), keeping `row.key` unambiguous.
 */
export function buildScopeContext(input: ScopeContextInput): ExprContext {
  const ctx: ExprContext = { app: { id: input.appId } };
  if (input.panelId !== undefined) {
    ctx['panel'] = { id: input.panelId };
  }
  if (input.viewId !== undefined) {
    ctx['view'] = {
      id: input.viewId,
      refreshable: input.viewRefreshable ?? false,
      refreshing: input.viewRefreshing ?? false,
      searchable: input.viewSearchable ?? false,
      columnsChoosable: input.viewColumnsChoosable ?? false,
    };
  }
  if (input.selection !== undefined) {
    ctx['selection'] = input.selection;
  }
  if (input.row !== undefined) {
    ctx['row'] = { ...input.row.columns, key: input.row.key };
  }
  return ctx;
}

/**
 * The selected rows carried in an invocation context (`selection.rows`, each row = its column values +
 * the reserved `key`), for a per-row bulk fan-out (B4a-2). Returns `[]` when the context carries no
 * selection (a global/menu action, or an empty selection).
 *
 * NB: this can be SHORTER than {@link selectionCount} — a selected row that has scrolled out of the grid's
 * loaded window and isn't in its snapshot cache resolves no row values. The bulk fan-out treats a shortfall
 * as "some selected rows can't be read" and refuses to submit a partial group (fail-closed).
 */
export function selectionRows(ctx: ExprContext): Record<string, unknown>[] {
  const selection = ctx['selection'];
  if (selection !== null && typeof selection === 'object' && 'rows' in selection) {
    const rows = selection.rows;
    if (Array.isArray(rows)) {
      return rows as Record<string, unknown>[];
    }
  }
  return [];
}

/** The number of rows the context reports selected (`selection.count`), or 0 when it carries no selection.
 *  May exceed `selectionRows(ctx).length` when a selected row's values aren't currently readable. */
export function selectionCount(ctx: ExprContext): number {
  const selection = ctx['selection'];
  if (selection !== null && typeof selection === 'object' && 'count' in selection) {
    const count = selection.count;
    if (typeof count === 'number') {
      return count;
    }
  }
  return 0;
}

/**
 * The selection KEYS the context reports (`selection.keys`), or `[]` when it carries none.
 *
 * Keys, not rows: an invocation snapshot names what it will act on, and a key is an identity while a
 * row is a snapshot of values that were true when it was read (ADR-0029 §2's `selection.rows` lesson).
 * Unlike {@link selectionRows} this is never short — a selected row scrolled out of the loaded window
 * still has a key.
 */
export function selectionKeys(ctx: ExprContext): string[] {
  const selection = ctx['selection'];
  if (selection !== null && typeof selection === 'object' && 'keys' in selection) {
    const keys = selection.keys;
    if (Array.isArray(keys)) {
      return keys.filter((k): k is string => typeof k === 'string');
    }
  }
  return [];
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

/** The selection count in a context (`selection.count`), or undefined when there's no selection snapshot. */
function selectionCountOf(ctx: ExprContext): number | undefined {
  const selection = ctx['selection'];
  if (typeof selection === 'object' && selection !== null && !Array.isArray(selection)) {
    const count = (selection as Record<string, unknown>)['count'];
    return typeof count === 'number' ? count : undefined;
  }
  return undefined;
}

/**
 * Resolve an action's visibility + enablement against a context: `visibleWhen`/`enabledWhen` guards (a
 * missing guard defaults true; a runtime error fails closed to false). When the action declares a
 * `selection` requirement it is factored into enablement using `ctx.selection.count`; if the action needs
 * a selection but the context carries none, the action is disabled (fail-closed).
 */
export function evaluateAction(
  action: ActionModel,
  ctx: ExprContext
): { visible: boolean; enabled: boolean } {
  const visible = action.visibleWhen ? action.visibleWhen.bool(ctx) : true;
  const guardEnabled = action.enabledWhen ? action.enabledWhen.bool(ctx) : true;
  let selectionEnabled = true;
  if (action.selection !== undefined) {
    const count = selectionCountOf(ctx);
    selectionEnabled = count !== undefined && selectionAllows(action.selection, count);
  }
  return { visible, enabled: guardEnabled && selectionEnabled };
}
