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
import type { CommandDefinition } from '@soliscode/components';
import type { ConnectionClient, PanelRow } from '@soliscode/connection';
import type { CommandTracker } from '@soliscode/data';
import { memberPathsOf, type CompiledExpr, type ExprContext } from '@soliscode/expr';

import { buildScopeContext, evaluateAction } from './action-context.js';
import { createBoundToggleObserver, type BoundToggleObserver } from './bound-toggle.js';
import type { ScopedAction } from './action-placement.js';
import { presentAction } from './action-presentation.js';
import {
  cancelOptions,
  currentOptions,
  dropdownDepsFor,
  requestOptions,
  type DropdownOptionsRuntime,
} from './dropdown-options.js';
import { commandTargetOf, submitToggle } from './toggle-invoke.js';
import { toggleKey, type TogglePendingStore } from './toggle-pending.js';
import { resolveToggleState } from './toggle-state.js';
import { subjectKeys } from './use-bound-toggle.js';
import type { ActionModel } from './interpreter.js';

/** A data-backed toggle's state expression, when the action is one. */
function stateExpr(action: ActionModel): CompiledExpr | undefined {
  return action.state?.kind === 'when' ? action.state.when : undefined;
}

/** A BOUND toggle's state source, when the action is one (ADR-0029 §2, slice 1b-2). */
function boundState(
  action: ActionModel
): Extract<ActionModel['state'], { kind: 'table' }> | undefined {
  return action.state?.kind === 'table' ? action.state : undefined;
}

/** Whether this action is a data-backed toggle at all, in either form. */
function isDataToggle(action: ActionModel): boolean {
  return stateExpr(action) !== undefined || boundState(action) !== undefined;
}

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
  /** `choice` is a DROPDOWN's picked value (ADR-0029 §3); absent for every other control. */
  invoke: (action: ActionModel, ctx: ExprContext, choice?: string) => void;
  /**
   * What a dropdown declaring `optionsFromServer` needs to ask (ADR-0029 §7, #152).
   *
   * The row-inline popup is the THIRD dropdown surface, and the one an MR review found unwired after
   * this issue's own fix — the resolver existed, `presentAction` accepted it, and this caller passed
   * nothing, so a row-inline dropdown went on rendering its declared enum. That is the defect #152 is,
   * reproduced inside the fix for it.
   */
  dropdownOptions?: DropdownOptionsRuntime;
  /**
   * Data-backed toggles (ADR-0029 §2, slice 1b-1b). Omitted by a caller with no command runtime —
   * such a toggle then renders its state and refuses the click rather than throwing, which is the
   * degraded path a view with no tracker genuinely is.
   */
  toggles?: {
    pending: TogglePendingStore;
    /**
     * `panelId/viewId` — the view half of a toggle's identity, the row supplying the rest.
     *
     * **Assumed unique among mounted views**, because the column's `dispose` sweeps the store by this
     * prefix: two grids sharing one would clear each other's in-flight toggles. Not a new assumption —
     * the shell already keys `selectionRegistry.storeFor(viewKey)` and the view-readopt registry by
     * it, so a collision would cross-wire selection long before it reached a toggle. Stated here
     * because this is the first place where breaking it would be *silent*.
     */
    viewKey: string;
    tracker: Pick<CommandTracker, 'submit'> | null;
    /**
     * The live connection, for a BOUND toggle (`state.table`). Omitted, such a toggle renders
     * unknown-and-unavailable — the honest answer for a surface that cannot observe.
     */
    connection?: Pick<ConnectionClient, 'subscribe'>;
    command: (id: string) => CommandDefinition | undefined;
    onFailure: (message: string) => void;
  };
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
  const toggles = deps.toggles;
  // ONE observer per bound action, owned by the COLUMN and shared by every pooled cell — never one
  // per cell. Fifty visible rows would otherwise open fifty subscriptions of a 200-per-session
  // budget, from a single grid. Its subject set is the union of the keys the cells are currently
  // bound to, so it tracks the viewport without the viewport driving its window.
  const observers = new Map<string, BoundToggleObserver>();
  // action id → (CELL id → subject key). Keyed by cell rather than by row: a cell is the thing that
  // holds a binding, and two cells transiently showing the same row (a rebind mid-scroll) would
  // otherwise conflate into one entry that the first to release deletes for both.
  const subjects = new Map<string, Map<string, string>>();
  let nextCellId = 0;
  const listeners = new Set<() => void>();
  const observerFor = (action: ActionModel): BoundToggleObserver | undefined => {
    const bound = boundState(action);
    const connection = toggles?.connection;
    if (!bound || !connection) {
      return undefined;
    }
    let observer = observers.get(action.id);
    if (!observer) {
      observer = createBoundToggleObserver({
        connection,
        table: bound.table,
        keyColumn: bound.keyColumn,
        column: bound.column,
      });
      observer.subscribe(() => {
        for (const listener of [...listeners]) {
          listener();
        }
      });
      observers.set(action.id, observer);
    }
    return observer;
  };
  /** Record (or drop) one cell's subject for an action, and re-point the observer at the union. */
  const setSubject = (action: ActionModel, cellId: string, subject: string | undefined): void => {
    const observer = observerFor(action);
    if (!observer) {
      return;
    }
    let byCell = subjects.get(action.id);
    if (!byCell) {
      byCell = new Map();
      subjects.set(action.id, byCell);
    }
    if (subject === undefined) {
      byCell.delete(cellId);
    } else {
      byCell.set(cellId, subject);
    }
    observer.setSubjects([...byCell.values()]);
  };
  return {
    width: inline.length * AFFORDANCE_WIDTH_PX,
    create: (cell) =>
      createCell(cell, inline, deps, {
        observerFor,
        setSubject,
        listeners,
        cellId: `c${String(nextCellId++)}`,
      }),
    // The grid's teardown is the only moment that means "this view is gone". A pending set is keyed by
    // (view, action, subject) and clears when the DATA agrees, so one whose row or view disappears first —
    // a successful command whose row is then deleted, a panel closed mid-flight — has nothing left to
    // clear it and would sit in the store for the life of the shell, ready to render a returning row
    // as pending on the strength of a set that finished long ago. A cell's `dispose` cannot do this
    // job: it also fires on ordinary pooling churn.
    ...(toggles
      ? {
          dispose: () => {
            toggles.pending.clearView(toggles.viewKey);
            for (const observer of observers.values()) {
              observer.dispose();
            }
            observers.clear();
            subjects.clear();
            listeners.clear();
          },
        }
      : {}),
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
  // `state.when` belongs here as much as the guards do (ADR-0029 §2, slice 1b-1b). It is the
  // expression that decides what the toggle SHOWS, so leaving it out would memoize a control into
  // never noticing its own state change — a data-backed toggle that reads the row and then ignores
  // it. Exactly the shape 1b-1a's review kept finding: a fix that moves the defect one step along.
  const guards = [action.enabledWhen, action.visibleWhen, stateExpr(action)].filter(
    (g) => g !== undefined
  );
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

/** The column-owned observer seam a cell reads its bound state through. */
interface BoundSeam {
  observerFor: (action: ActionModel) => BoundToggleObserver | undefined;
  setSubject: (action: ActionModel, cellId: string, subject: string | undefined) => void;
  listeners: Set<() => void>;
  /** This cell's identity in the column's subject bookkeeping — stable for its whole life. */
  cellId: string;
}

function createCell(
  cell: HTMLElement,
  actions: ActionModel[],
  deps: RowInlineDeps,
  seam: BoundSeam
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
  let bound: PanelRow | undefined;
  let enabled = new Map<string, boolean>();

  const contextFor = (row: PanelRow): ExprContext =>
    buildScopeContext({
      appId: deps.appId,
      panelId: deps.panelId,
      viewId: deps.viewId,
      row: { key: row.key, columns: row.fields },
    });

  const render = (): void => {
    const current = bound;
    enabled = new Map();
    for (const { action, control } of built) {
      if (!current) {
        control.el.hidden = true;
        enabled.set(action.id, false);
        continue;
      }
      const ctx = contextFor(current);
      const guard = evaluateAction(action, ctx);
      // A data-backed toggle's state, and whether it is mid-flight. Pending is read here rather than
      // observed through a subscription because the grid re-renders this cell on every delta — which
      // is the whole reason ADR-0029's amendment moved these controls into the row.
      const when = stateExpr(action);
      // NOT named `bound` — that is this cell's bound ROW, and shadowing it here made every
      // invocation below resolve a toggle's state source where it wanted the row. The compiler
      // caught it; the lesson is the project's own `HiddenField` rule, one scope in.
      const source = boundState(action);
      // A BOUND toggle resolves its subject from the row, tells the column, and reads the value the
      // column's ONE subscription observed. The expression form reads the row it is already given.
      let subject: string | undefined;
      if (source) {
        // EXACTLY one, or none. A row-scope key that resolves to several subjects is not a row's
        // identity, and taking the first would silently answer about one of them while the control
        // claims to be about this row — the same narrowing `subjectKeys` refuses for a list with an
        // unusable element, one level up.
        const resolved = subjectKeys(source.key, ctx);
        subject = resolved.length === 1 ? resolved[0] : undefined;
        seam.setSubject(action, seam.cellId, subject);
      }
      const state = when
        ? resolveToggleState(when, ctx)
        : subject === undefined
          ? undefined
          : seam.observerFor(action)?.stateOf(subject);
      // Keyed by the SUBJECT, which for the expression form IS the row and for the bound form is
      // whatever `state.key` resolved to. Keying a bound toggle by `row.key` would display and clear
      // pending against an identity the command never mentioned — and two rows sharing one subject
      // would leave the second clickable, able to submit a duplicate set.
      const subjectKey = source ? subject : current.key;
      const key =
        isDataToggle(action) && deps.toggles && subjectKey !== undefined
          ? toggleKey(deps.toggles.viewKey, action.id, subjectKey)
          : undefined;
      const pending =
        key !== undefined && deps.toggles !== undefined
          ? deps.toggles.pending.isPending(key, state)
          : false;
      // Not actionable while in flight, nor while the state is not determinate: a toggle that cannot
      // say what it is must not accept a click that would mean something it never showed.
      //
      // `visible` belongs in this AND, not only on the element. Hiding is a style, and a hidden
      // button still answers a queued or programmatic click — the affordance refuses on the model's
      // `disabled`, so a hidden control that reported itself enabled would invoke.
      // Resolved BEFORE either notion of enablement, because §7's latch disables the CONTROL — an
      // error, a timeout or an empty option list makes it inert until the question changes. Two
      // things read it and both must agree: the model's `disabled`, and the FOCUSABILITY map the
      // grid uses. Computing it inside the options spread reached neither, so a dropdown the server
      // had disabled stayed clickable and opened an empty list; computing it for the model alone
      // left a natively-disabled button the grid still offered to the keyboard.
      // `current`, not the mutable outer `bound` — the same shadowing hazard this file calls out
      // where it captures the binding at the top of `render`.
      const rowKey = current.key;
      const dropdownDeps = dropdownDepsFor(deps.dropdownOptions, action, {
        container: 'row-inline',
        instance: `${deps.panelId}/${deps.viewId}/${rowKey}`,
        // This affordance's subject is the row it sits in, and every visible row hosts its own copy
        // asking its own question.
        selectionKeys: () => [rowKey],
      });
      const dropdownState =
        dropdownDeps === undefined ? undefined : currentOptions(action, dropdownDeps);
      const determinate = !isDataToggle(action) || state !== undefined;
      // §7's latch is a hard refusal, not a guard: it survives until the question itself changes.
      const latched = dropdownState?.disabledReason !== undefined;
      const actionable = guard.visible && guard.enabled && determinate && !pending && !latched;
      control.el.hidden = !guard.visible;
      // FOCUSABLE, which is not the same thing, and must agree with which form of disabling the
      // renderer applies. A PENDING control is only ARIA-disabled and keeps focus — precisely so the
      // keyboard user who just activated it is not thrown out of cell-interaction mode by their own
      // click — so pending WINS over a guard that flips or a state that goes unreadable while the
      // set is in flight: that is the moment focus should least be yanked away. Everything else
      // unavailable is natively disabled and genuinely unfocusable.
      enabled.set(
        action.id,
        guard.visible && (pending || (guard.enabled && determinate && !latched))
      );
      control.update(
        presentAction(action, {
          enabled: actionable,
          ...(dropdownDeps === undefined || dropdownState === undefined
            ? {}
            : {
                options: {
                  ...dropdownState,
                  onOpen: () => {
                    // Twice: once so §7's busy state shows, once when the answer lands. The
                    // affordance is imperative, so `render()` rebuilds its popup from the new model.
                    const pending = requestOptions(action, dropdownDeps);
                    render();
                    void pending?.then(render);
                  },
                  onClose: () => {
                    cancelOptions(action, dropdownDeps);
                  },
                },
              }),
          ...(isDataToggle(action) ? { toggle: { state, pending } } : {}),
          onSelect: (value) => {
            // Resolved from `bound` at PICK time, exactly as `onInvoke` is and for the same reason:
            // the memo skips re-rendering when no guard input changed, so a context captured at
            // render would go stale on the next delta and bind against the row as it then was.
            const at = bound;
            if (at) {
              deps.invoke(action, contextFor(at), value);
            }
          },
          onInvoke: () => {
            // The context is built HERE, from the row bound at this moment — not captured at render.
            // The memo below skips re-rendering when no guard input changed, so a render-time context
            // would go stale on the very next delta and the command's `bind` would resolve against the
            // row as it was when the guards last ran. Found in MR review round 2, and worst for an
            // UNGUARDED action: it watches nothing, so every delta after the first was skipped.
            const at = bound;
            if (!at) {
              return;
            }
            if (!isDataToggle(action)) {
              deps.invoke(action, contextFor(at));
              return;
            }
            // A toggle SUBMITS; it never opens a form (ADR-0029 §1). The request carries what this
            // render showed — recomputing here would send the opposite of what the user clicked if
            // the data moved in between.
            submitToggleFor(action, at, { state, pending, subject: subjectKey }, deps);
          },
        }),
        deps.labelStyle
      );
    }
  };

  // A pending change is not a row change, so no `update` carries it: `begin` fires on the click and
  // `fail` on a reject or timeout, both while the row sits still. Re-rendering DIRECTLY (not through
  // `update`) is deliberate — the memo compares row fields, which have not moved, and would skip.
  // One subscription per pooled cell, released on dispose.
  //
  // Only cells that actually hold a toggle subscribe. The store is shell-wide, so without this every
  // pooled cell of every open grid would re-render on any one toggle's click — including the cells of
  // views whose inline actions are all plain buttons, which have nothing to learn from it. What
  // remains is bounded by the visible rows that DO hold toggles, and costs a click, not a delta.
  // `isDataToggle`, not `stateExpr`: a BOUND toggle reads pending exactly as the expression form
  // does, so restricting the subscription to the expression form left a bound inline click beginning
  // pending that the cell never re-rendered to show. The third time this slice that "a pending
  // change is not a data change" has had to be re-learned by a surface written after the fix.
  const hasToggle = built.some(({ action }) => isDataToggle(action));
  const offPending =
    hasToggle && deps.toggles
      ? deps.toggles.pending.subscribe(() => {
          render();
        })
      : undefined;
  // A BOUND toggle's value arrives on the COLUMN's subscription, not on this row's delta — the grid
  // has no reason to rebind the cell for it. So the cell listens to the column and re-renders
  // directly, the same bypass the pending store needs and for the same reason.
  const boundListener = (): void => {
    render();
  };
  if (built.some(({ action }) => boundState(action) !== undefined)) {
    seam.listeners.add(boundListener);
  }

  return {
    update(row) {
      // A rebind to a DIFFERENT row dismisses any open dropdown. The element survives recycling and
      // so does a list hanging off it, so one left open would be picked against a row it was never
      // opened over — the same recycling defect the rest of this file guards, wearing a popup.
      if (bound !== undefined && bound.key !== row.key) {
        for (const { control } of built) {
          control.closePopup();
        }
      }
      // Skip the guard work when nothing a guard READS has changed. `update` runs per visible row per
      // delta, so this is what keeps `visibleRows × actions` expression evaluations off the hot path.
      // The BINDING always refreshes — it is what a click resolves against. Only the guard work is
      // memoized, because that is the part that costs `visibleRows x actions` expression walks.
      const previous = bound;
      bound = row;
      const key = memoKey(row, watchedAll);
      if (key !== undefined && key === lastKey && previous?.key === row.key) {
        return;
      }
      lastKey = key;
      render();
    },
    release() {
      for (const { control } of built) {
        control.closePopup(); // the row under this cell is going away; its list must not outlive it
      }
      const previous = bound;
      // Clearing `bound` FIRST is load-bearing, not tidiness. `setSubject` re-points the column's
      // observer, which notifies synchronously, which re-renders every cell — including this one. With
      // `bound` still set, that re-render re-adds the very subject the next line is dropping, and the
      // filter ends up back where it started. Found by a test that asserted the filter, not the render.
      //
      // It also defeats the memo, which is the older reason: the skip requires the SAME row key, and
      // there is no bound row after this. A `lastKey = undefined` beside it looked prudent and was
      // dead — it survived its mutation, which is how a guard that cannot fail announces itself.
      bound = undefined;
      if (previous) {
        for (const { action } of built) {
          seam.setSubject(action, seam.cellId, undefined);
        }
      }
      render();
    },
    controls(): RowAffordance[] {
      // EVERY control, including hidden ones — with `enabled` false for those. Excluding them looked
      // right (a hidden element cannot take focus) and leaked: the grid iterates this list to CLEAR
      // `tabIndex`, so a focused affordance that `visibleWhen` hid kept `tabIndex = 0` and re-entered
      // the page tab order when it came back. The grid already filters on `enabled` for roving, so
      // reporting them costs nothing there.
      return built.map(({ action, control }) => ({
        id: action.id,
        el: control.el,
        enabled: enabled.get(action.id) === true,
      }));
    },
    dispose() {
      offPending?.();
      seam.listeners.delete(boundListener);
      // The cell's subjects go with it: the column's filter must not keep asking about rows no cell
      // is showing.
      for (const { action } of built) {
        seam.setSubject(action, seam.cellId, undefined);
      }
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
    // The TYPE is part of the key. `String(1)` and `String('1')` are the same string, and so are
    // `true` and `'true'` — but the expression evaluator compares strictly, so a guard's verdict can
    // change across exactly that pair while an untyped key says nothing moved. Found in MR review.
    parts.push(`${field}\u0000${typeof value}\u0000${String(value)}`);
  }
  return parts.join('\u0001');
}

/**
 * Submit a data-backed toggle's SET for one row, or do nothing and say why in the notification.
 *
 * A toggle needs a command target and a live tracker; a view with neither renders the control (its
 * state is still true information) and refuses the click, rather than pretending to act.
 */
function submitToggleFor(
  action: ActionModel,
  row: PanelRow,
  request: { state: boolean | undefined; pending: boolean; subject: string | undefined },
  deps: RowInlineDeps
): void {
  const toggles = deps.toggles;
  const target = commandTargetOf(action);
  if (!toggles || !target || !toggles.tracker || request.pending || request.subject === undefined) {
    return;
  }
  const command = toggles.command(target.command);
  if (!command) {
    return; // publish validation rejects an unknown command; this is the defensive half
  }
  if (request.state === undefined) {
    return; // not determinate — the control is disabled, and this is the belt to that braces
  }
  submitToggle(
    target,
    command,
    // The SAME builder the guards evaluated against and the row menu invokes through. Spelling the
    // context out here would be a second opinion about what `row.key` means, and the kind that agrees
    // today and drifts the first time the shape changes on one side only.
    buildScopeContext({
      appId: deps.appId,
      panelId: deps.panelId,
      viewId: deps.viewId,
      row: { key: row.key, columns: row.fields },
    }),
    {
      tracker: toggles.tracker,
      pending: toggles.pending,
      // The SUBJECT the render resolved, carried like the state is and for the same reason: it is
      // what the surface showed pending, so it must be what the submit pends.
      keys: [toggleKey(toggles.viewKey, action.id, request.subject)],
      request: { current: request.state, next: !request.state },
      onFailure: toggles.onFailure,
    }
  );
}
