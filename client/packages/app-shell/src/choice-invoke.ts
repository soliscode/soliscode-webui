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
import type { CommandTracker } from '@soliscode/data';
import type { ExprContext } from '@soliscode/expr';

import { bindParams, type CommandTarget } from './toggle-invoke.js';

export interface ChoiceSubmitDeps {
  tracker: Pick<CommandTracker, 'submit'>;
  /** Surfaced when the command is rejected or times out. */
  onFailure?: (message: string) => void;
}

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
  let handle;
  try {
    handle = deps.tracker.submit(command.id, params as never, { timeoutMs: command.timeoutMs });
  } catch (error) {
    deps.onFailure?.(error instanceof Error ? error.message : 'The command could not be sent.');
    return false;
  }
  const unknownOutcome = (): void => {
    deps.onFailure?.(command.unknownOutcomeGuidance ?? 'The outcome of this command is unknown.');
  };
  // One chain, rejection as `then`'s second argument — a separate `.catch` would leave the `.then`'s
  // own derived promise unhandled, which is an unhandled rejection reported nowhere near its cause.
  void handle.settled.then((state) => {
    if (state.phase === 'reject') {
      deps.onFailure?.(state.message);
    } else if (state.phase === 'timeout') {
      unknownOutcome();
    }
  }, unknownOutcome);
  return true;
}
