/**
 * Row actions rendered INLINE in the grid (ADR-0029 §2 amendment, #148 slice 1b-1a).
 *
 * `placement: "row-inline"` has been declared since ADR-0019 and never implemented — `showsInRowMenu`
 * routed it to the row menu, its own comment calling that "a TEMPORARY fallback until inline row
 * affordances land". This is where they land.
 *
 * The grid owns the column, the pooling and the focus (grid.md); this owns *what* is in the cell. It
 * lives in app-shell for the same reason the row menu does: `@soliscode/components` stays free of the
 * action registry (ADR-0019), so the registry-aware half is passed in as a configured seam.
 */
import {
  createInlineAffordance,
  type LabelStyle,
  type RowActionCellHandle,
  type RowActionColumn,
  type RowAffordance,
} from '@soliscode/components';
import type { PanelRow } from '@soliscode/connection';
import type { ExprContext } from '@soliscode/expr';

import { buildScopeContext, evaluateAction } from './action-context.js';
import type { ScopedAction } from './action-placement.js';
import { presentAction } from './action-presentation.js';
import type { ActionModel } from './interpreter.js';

/** Roughly one affordance's width, for the fixed synthetic column. */
const AFFORDANCE_WIDTH_PX = 28;

/**
 * Which actions render inline in a row (ADR-0029; the mirror of `showsInRowMenu`).
 *
 * **Own-scope only.** A row action opts in with `placement: "row-inline"`; an inherited view, panel or
 * global action does not, whatever it declares. A toolbar or menu default leaking into every row of
 * every grid is the "control that appears where nobody put it" failure the placement rules exist to
 * prevent, and the row menu's predicate already draws the line in the same place.
 */
export function showsInline({ action, scope }: ScopedAction): boolean {
  return scope === 'row' && action.placement === 'row-inline';
}

export interface RowInlineDeps {
  /** The row-scope actions for this view, tagged with scope (`resolveWithScope({row})`). */
  actions: ScopedAction[];
  appId: string;
  panelId: string;
  viewId: string;
  /** The container's effective label-style; inline affordances are usually icon-only. */
  labelStyle: LabelStyle;
  invoke: (action: ActionModel, ctx: ExprContext) => void;
}

/**
 * Build the grid's action-column configuration, or `undefined` when no action renders inline — the
 * grid then adds no column at all, so a view without inline actions pays nothing.
 */
export function rowInlineColumn(deps: RowInlineDeps): RowActionColumn | undefined {
  const inline = deps.actions.filter(showsInline).map((scoped) => scoped.action);
  if (inline.length === 0) {
    return undefined;
  }
  return {
    width: inline.length * AFFORDANCE_WIDTH_PX,
    create: (cell) => createCell(cell, inline, deps),
  };
}

function createCell(
  cell: HTMLElement,
  actions: ActionModel[],
  deps: RowInlineDeps
): RowActionCellHandle {
  // One control per action, built ONCE for the life of the pooled cell and updated in place. The grid
  // rewrites a cell's textContent on every bind, which is why these live in their own column.
  const built = actions.map((action) => ({ action, control: createInlineAffordance() }));
  for (const { control } of built) {
    cell.appendChild(control.el);
  }
  // The row this cell is currently bound to. Cleared on release, because the same DOM is reused for a
  // DIFFERENT key and an affordance that still acts on the old row is the defect this design is most
  // likely to have.
  let bound: { row: PanelRow; ctx: ExprContext } | undefined;
  let enabled = new Map<string, boolean>();

  const render = (): void => {
    const current = bound;
    enabled = new Map();
    for (const { action, control } of built) {
      if (!current) {
        control.el.hidden = true;
        enabled.set(action.id, false);
        continue;
      }
      const guard = evaluateAction(action, current.ctx);
      control.el.hidden = !guard.visible;
      enabled.set(action.id, guard.visible && guard.enabled);
      control.update(
        presentAction(action, {
          enabled: guard.enabled,
          onInvoke: () => {
            // Re-read `bound` at INVOKE time, not at render time: a delta between the two would
            // otherwise act on the row this cell used to hold.
            const at = bound;
            if (at) {
              deps.invoke(action, at.ctx);
            }
          },
        }),
        deps.labelStyle
      );
    }
  };

  return {
    update(row) {
      bound = {
        row,
        ctx: buildScopeContext({
          appId: deps.appId,
          panelId: deps.panelId,
          viewId: deps.viewId,
          row: { key: row.key, columns: row.fields },
        }),
      };
      render();
    },
    release() {
      bound = undefined;
      render();
    },
    controls(): RowAffordance[] {
      // Hidden controls are excluded outright rather than reported disabled: the grid roves over what
      // this returns, and a `hidden` element cannot take focus any more than a disabled one can.
      return built
        .filter(({ control }) => !control.el.hidden)
        .map(({ action, control }) => ({
          id: action.id,
          el: control.el,
          enabled: enabled.get(action.id) === true,
        }));
    },
    dispose() {
      for (const { control } of built) {
        control.dispose();
      }
    },
  };
}
