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
import { memberPathsOf, type ExprContext } from '@soliscode/expr';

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
  if (scope !== 'row' || action.placement !== 'row-inline') {
    return false;
  }
  // A `selection` requirement is meaningless here and would render a control that is permanently
  // disabled. ADR-0019's schema already says `selection` is **view-scope only**; an inline affordance
  // acts on THE ROW it sits in, and its context carries no selection — so `evaluateAction` would find
  // no `selection.count` and disable it forever. Dropping it is the same fail-closed treatment an
  // unknown `placement` gets: never render an affordance that cannot work.
  //
  // Deliberately NOT solved by plumbing the selection in: that would need every visible row's
  // affordances refreshed on every selection change, which is more of exactly the hot-path work the
  // memoization above exists to remove.
  return action.selection === undefined;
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

/**
 * The row fields an action's guards read, or `undefined` for "unknowable — always re-evaluate".
 *
 * Resolved ONCE per action when the column is built, never per row: this is the key that keeps guard
 * evaluation off the data-plane hot path (ADR-0019 L3). `update` runs for every visible row on every
 * delta, so evaluating `visibleRows × actions` expressions there is exactly the cost that rule exists
 * to prevent.
 */
function watchedFields(action: ActionModel): Set<string> | undefined {
  const guards = [action.enabledWhen, action.visibleWhen].filter((g) => g !== undefined);
  const fields = new Set<string>();
  for (const guard of guards) {
    const read = memberPathsOf(guard, 'row');
    if (read === undefined) {
      return undefined; // one unknowable guard makes the whole action unmemoizable
    }
    for (const field of read) {
      fields.add(field);
    }
  }
  return fields;
}

function createCell(
  cell: HTMLElement,
  actions: ActionModel[],
  deps: RowInlineDeps
): RowActionCellHandle {
  // One control per action, built ONCE for the life of the pooled cell and updated in place. The grid
  // rewrites a cell's textContent on every bind, which is why these live in their own column.
  const built = actions.map((action) => ({
    action,
    control: createInlineAffordance(),
    watched: watchedFields(action),
  }));
  /**
   * The union of every action's watched fields, or `undefined` when any is unknowable. A render is
   * skipped only when the key is unchanged AND the row key is the same — so the fail direction is
   * always "re-evaluate", never "assume nothing changed".
   */
  const watchedAll = built.reduce<Set<string> | undefined>(
    (acc, entry) =>
      acc === undefined || entry.watched === undefined
        ? undefined
        : new Set([...acc, ...entry.watched]),
    new Set<string>()
  );
  let lastKey: string | undefined;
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
      // Skip the guard work when nothing a guard READS has changed. `update` runs per visible row per
      // delta, so this is what keeps `visibleRows × actions` expression evaluations off the hot path.
      const key = memoKey(row, watchedAll);
      if (key !== undefined && key === lastKey && bound?.row.key === row.key) {
        return;
      }
      lastKey = key;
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
      // Clearing `bound` is enough to defeat the memo: the skip requires the SAME row key, and there
      // is no bound row after this. A `lastKey = undefined` beside it looked prudent and was dead —
      // it survived its mutation, which is how a guard that cannot fail announces itself.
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

/**
 * A comparison key over just the fields the guards read, or `undefined` when they cannot be known —
 * in which case the caller re-evaluates unconditionally.
 *
 * `undefined` also when a watched field holds a `Uint8Array`: comparing bytes per row would cost more
 * than the guard evaluations this avoids.
 */
function memoKey(row: PanelRow, watched: Set<string> | undefined): string | undefined {
  if (watched === undefined) {
    return undefined;
  }
  const parts: string[] = [];
  for (const field of watched) {
    const value = row.fields[field];
    if (typeof value === 'object') {
      // A bytes column (`FieldVal` admits `Uint8Array`). Stringifying it to compare would cost more
      // per row than the guard evaluations this is avoiding, so such a field simply is not memoized.
      return undefined;
    }
    parts.push(`${field}\u0000${String(value)}`);
  }
  return parts.join('\u0001');
}
