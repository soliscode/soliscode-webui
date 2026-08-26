/**
 * Submitting a **dropdown**'s pick (ADR-0029 §3, #148 slice 1c).
 *
 * A dropdown never opens a form, for the same reason a toggle does not (§1): everything the command
 * needs is bound except the one value the user just chose. The interpreter has already proved that —
 * exactly one param unbound, `enum`-typed, with declared values — so by the time a value arrives here
 * the invocation is complete by construction.
 *
 * It carries **no pending state**, deliberately. A dropdown declares no state source, so there is
 * nothing to compare a result against, and a pending indicator with no rule for resolving it is the
 * stuck control 1b-1b spent a slice bounding. Failure is reported; success is silent, and the next
 * delta shows whatever actually happened.
 */
import type { CommandDefinition } from '@soliscode/components';
import type { ExprContext } from '@soliscode/expr';

import { submitAndReport, type SubmitReportDeps } from './submit-invoke.js';
import { bindParams, type CommandTarget } from './toggle-invoke.js';

export type ChoiceSubmitDeps = SubmitReportDeps;

/**
 * Bind and submit the command with `value` supplied for the dropdown's param.
 *
 * Returns whether a command was sent. `false` means a bind did not resolve, which aborts rather than
 * sending a partial command — the same all-or-nothing rule the toggle, the form and the bulk
 * preflight already use.
 */
export function submitChoice(
  target: CommandTarget,
  command: CommandDefinition,
  ctx: ExprContext,
  value: string,
  deps: ChoiceSubmitDeps
): boolean {
  const param = target.param;
  if (param === undefined) {
    return false; // not a dropdown target; the interpreter drops these, and this is the defensive half
  }
  const params = bindParams(target, ctx);
  if (params === undefined) {
    return false;
  }
  // The chosen value goes in LAST and unconditionally. It cannot collide with a bind: publish and
  // interpret both reject a dropdown that binds its own param, precisely so the picker's value can
  // never be the one that loses.
  params[param] = value;
  // `bindParams` yields plain values; `submitAndReport` converts them through the command's own
  // declaration. That conversion was MISSING here before — the raw map was cast `as never` at the
  // submit call, which types clean and hands the worker encoder a value it cannot encode.
  // The submit + terminal reporting is shared with `mode: "submit"` (slice 4): one implementation, so
  // a dropdown's rejection reads the same as a button's — and gained the field-error flattening this
  // path had been dropping.
  return submitAndReport(command, params, deps);
}
