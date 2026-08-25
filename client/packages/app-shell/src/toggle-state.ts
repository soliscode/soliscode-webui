/**
 * Resolving a data-backed toggle's current state (ADR-0029 §2, #148 slice 1b-1b).
 *
 * `state.when` is **row scope only** after the §2 amendment, so this reads one row and answers
 * `true`, `false`, or **unknown**. The `mixed` verdict the ADR describes belongs to a multi-row
 * selection, which only the bound `state.table` form (slice 1b-2) can reach — a `state.when` toggle
 * has exactly one subject.
 */
import type { CompiledExpr, ExprContext } from '@soliscode/expr';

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
export function resolveToggleState(when: CompiledExpr, ctx: ExprContext): boolean | undefined {
  try {
    const value = when.eval(ctx);
    return value === undefined || value === null ? undefined : Boolean(value);
  } catch {
    return undefined;
  }
}
