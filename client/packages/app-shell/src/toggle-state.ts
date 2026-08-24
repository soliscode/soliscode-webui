/**
 * Resolving a data-backed toggle's current state (ADR-0029 §2, #148 slice 1b-1).
 *
 * A settings-backed toggle reads one value through its accessor. A data-backed one reads the *data*,
 * and at view scope that means reading it once per selected row — which is where the ADR's
 * determinate-only rule bites: **a toggle is disabled while a multi-selection disagrees.** No
 * tri-state rendering and no "turn all on" convention, so a click can never mean something the
 * control did not show.
 */
import type { ExprContext } from '@soliscode/expr';

import { selectionRows } from './action-context.js';
import type { ActionModel } from './interpreter.js';

/**
 * What a data-backed toggle reads.
 *
 * `value` is `undefined` precisely when the control must not claim a state: an expression that threw,
 * or a selection whose rows disagree. Rendering *unchecked* there would say "known false" about state
 * the control does not have — the same distinction the `state.when` scope rule exists for.
 */
export interface ResolvedToggleState {
  value: boolean | undefined;
  /** True when a multi-row selection disagrees, so the surface can disable rather than guess. */
  mixed: boolean;
}

const UNKNOWN: ResolvedToggleState = { value: undefined, mixed: false };

/**
 * Evaluate `state.when` against `ctx`, once per selected row when the context carries a selection.
 *
 * A **row**-scope toggle has one row and evaluates once. A **view**-scope toggle over N rows evaluates
 * N times against a per-row context: agreement gives that value, disagreement gives `mixed`. A view
 * toggle with no selection has nothing to read and reports unknown — it is the guard's job
 * (`selection.min`) to disable it, not this function's job to invent a state.
 */
export function resolveToggleState(action: ActionModel, ctx: ExprContext): ResolvedToggleState {
  const state = action.state;
  if (state === undefined || state.kind !== 'when') {
    return UNKNOWN;
  }
  const rows = selectionRows(ctx);
  // Row scope (or any context whose `row` is the subject): evaluate once, against the context as given.
  if (rows.length === 0) {
    return ctx['row'] === undefined ? UNKNOWN : { value: evaluate(state.when, ctx), mixed: false };
  }
  let agreed: boolean | undefined;
  for (const row of rows) {
    // Each row becomes `row` in its own evaluation, so `row.status == 'ACTIVE'` means the same thing
    // at view scope as at row scope — one spelling, not two.
    const value = evaluate(state.when, { ...ctx, row });
    if (value === undefined) {
      return UNKNOWN; // one unreadable row makes the whole answer unknown, never a partial verdict
    }
    if (agreed === undefined) {
      agreed = value;
    } else if (agreed !== value) {
      return { value: undefined, mixed: true };
    }
  }
  return { value: agreed, mixed: false };
}

/**
 * Evaluate the state expression to `true`, `false`, or **unknown**.
 *
 * Deliberately `eval`, not `bool`. `CompiledExpr.bool` swallows every runtime failure to `false`, and
 * that is right for `enabledWhen`/`visibleWhen` — hidden or disabled is the safe answer. It is the
 * wrong answer here, because a toggle's `false` is a CLAIM about the data ("this row is not active"),
 * and an expression that threw knows nothing. Rendering unchecked would invite a click based on state
 * that was never read.
 *
 * A `null`/`undefined` result is unknown for the same reason: `row.missing` on a row that does not
 * carry the field is an absent value, not a false one. Anything else follows the framework's usual
 * truthiness, so a `1`/`0` column reads as a state without needing a comparison.
 */
function evaluate(
  when: { eval: (ctx: ExprContext) => unknown },
  ctx: ExprContext
): boolean | undefined {
  try {
    const value = when.eval(ctx);
    return value === undefined || value === null ? undefined : Boolean(value);
  } catch {
    return undefined;
  }
}
