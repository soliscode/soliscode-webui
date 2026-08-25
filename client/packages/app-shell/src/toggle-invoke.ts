/**
 * Submitting a data-backed toggle (ADR-0029 §2, #148 slice 1b-1b).
 *
 * A toggle never opens a form: everything its command needs is bound, and the one value the user is
 * choosing — the next state — is put into the evaluation context so `bind` can name it with the
 * grammar that already exists. Separate from the surfaces so the state machine is testable without a
 * grid or a shell.
 */
import type { CommandDefinition } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/data';
import type { ExprContext } from '@soliscode/expr';

import type { ActionModel, ActionTarget } from './interpreter.js';
import type { TogglePendingStore } from './toggle-pending.js';

/** A `command` target, narrowed — the only target kind that can carry a desired state. */
type CommandTarget = Extract<ActionTarget, { kind: 'command' }>;

export interface ToggleSubmitDeps {
  tracker: Pick<CommandTracker, 'submit'>;
  pending: TogglePendingStore;
  /** This toggle's identity (see `toggleKey`) — the same key the surface reads its pending state by. */
  key: string;
  /**
   * The state the surface RENDERED and the value its click asked for.
   *
   * Passed in rather than recomputed here: the click means "make it `next`", and that instruction has
   * to survive the trip even if the data moves underneath it. Recomputing looked equivalent and was
   * not — if the authoritative value changed between render and click the command would send the
   * OPPOSITE of what the user asked for, and `begin`'s no-op guard would be unreachable, because a
   * locally derived `!observed` can never equal `observed`.
   */
  request: { current: boolean | undefined; next: boolean };
  /** Surfaced when the command is rejected or times out; the toggle itself only clears its pending. */
  onFailure?: (message: string) => void;
}

/**
 * Bind and submit the toggle's **set**, or do nothing.
 *
 * Returns whether a command was sent, which is what the tests assert — "did not send" is a real
 * outcome here with three distinct causes worth keeping apart:
 *  - the rendered state was unknown, so there was nothing determinate to invert;
 *  - the data already holds the requested value, so the set is a no-op whose confirmation could never
 *    arrive as a change (the deadlock `TogglePendingStore.begin` exists to prevent);
 *  - a bind failed to resolve, which aborts rather than sending a partial command — the same
 *    all-or-nothing rule the form path and the bulk preflight already use.
 */
export function submitToggle(
  target: CommandTarget,
  command: CommandDefinition,
  ctx: ExprContext,
  deps: ToggleSubmitDeps
): boolean {
  const { current, next } = deps.request;
  if (current === undefined) {
    return false; // unknown — the surface disables these; this is the belt to that braces
  }
  if (!deps.pending.begin(deps.key, next, current)) {
    return false;
  }
  // `state` is the ONE thing this invocation adds to the context, so `bind: { active: "state.next" }`
  // works through the existing expression grammar rather than a second spelling. `current` is carried
  // too: a command that wants a compare-and-set has the value it is replacing.
  const bindCtx: ExprContext = { ...ctx, state: { current, next } };
  const params: Record<string, unknown> = {};
  for (const [param, expr] of Object.entries(target.bind ?? {})) {
    let value: unknown;
    try {
      value = expr.eval(bindCtx);
    } catch {
      deps.pending.fail(deps.key);
      return false;
    }
    if (value === undefined) {
      deps.pending.fail(deps.key);
      return false;
    }
    params[param] = value;
  }
  const handle = deps.tracker.submit(command.id, params as never, {
    timeoutMs: command.timeoutMs,
  });
  void handle.settled.then((state) => {
    // A terminal SUCCESS deliberately does not clear pending: the command is acknowledged, but the
    // state is not the acknowledgement, and clearing here would re-enable a control still showing the
    // old value (ADR-0029 §2). Only the data clears it. A failure has no state coming at all.
    if (state.phase === 'reject') {
      deps.pending.fail(deps.key);
      deps.onFailure?.(state.message);
    } else if (state.phase === 'timeout') {
      deps.pending.fail(deps.key);
      deps.onFailure?.(command.unknownOutcomeGuidance ?? 'The outcome of this command is unknown.');
    }
  });
  return true;
}

/** The action's command target, when it has one — a data-backed toggle must. */
export function commandTargetOf(action: ActionModel): CommandTarget | undefined {
  return action.target.kind === 'command' ? action.target : undefined;
}
