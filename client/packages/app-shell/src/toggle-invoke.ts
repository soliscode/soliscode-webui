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
export type CommandTarget = Extract<ActionTarget, { kind: 'command' }>;

/**
 * Resolve a target's `bind` map against a context, or `undefined` if ANY of it fails.
 *
 * All-or-nothing on purpose, and shared between the toggle and the dropdown so the rule has one
 * implementation: an unresolved bind aborts rather than sending a partial command, which is what the
 * form path and the bulk preflight already do. `undefined` and a thrown expression are the same
 * answer — the caller could not build the invocation it was asked for.
 */
export function bindParams(
  target: CommandTarget,
  ctx: ExprContext
): Record<string, unknown> | undefined {
  const params: Record<string, unknown> = {};
  for (const [param, expr] of Object.entries(target.bind ?? {})) {
    let value: unknown;
    try {
      value = expr.eval(ctx);
    } catch {
      return undefined;
    }
    if (value === undefined) {
      return undefined;
    }
    params[param] = value;
  }
  return params;
}

export interface ToggleSubmitDeps {
  tracker: Pick<CommandTracker, 'submit'>;
  pending: TogglePendingStore;
  /**
   * The pending identities this submit covers — one per SUBJECT, and the same keys the surface reads
   * its pending state by (see `toggleKey`).
   *
   * A list, not a single key, because one command can act on N subjects: a toolbar toggle over a
   * multi-row selection submits once and is confirmed N times, each row clearing its own entry. An
   * earlier version began N entries here and could only ever clear the FIRST, so a rejected command
   * left every other row pending until the view was torn down — the stuck control this machinery
   * exists to prevent, reintroduced by the surface that was supposed to use it.
   */
  keys: readonly string[];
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
  /** Injectable for tests; defaults to `setTimeout`. */
  schedule?: (fn: () => void, ms: number) => void;
}

/**
 * The floor on the confirmation deadline (see {@link submitToggle}). A command may declare a small or
 * absent `timeoutMs`, and a deadline of zero would report "not confirmed" in the same turn the data is
 * still in flight — a warning about a set that is working.
 */
const MIN_CONFIRM_MS = 1_000;

/** Told to the user when a command succeeded but its state never arrived. Not a failure — a doubt. */
function unconfirmedMessage(command: CommandDefinition): string {
  const guidance = command.unknownOutcomeGuidance;
  const base =
    'The command completed, but the new state was not confirmed — the value shown may be stale.';
  return guidance === undefined || guidance === '' ? base : `${base} ${guidance}`;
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
  // Every subject enters pending together, and each carries its own token so a later settlement can
  // only clear the attempt it belongs to. If NONE could begin there is nothing to ask for.
  const tokens = new Map<string, number>();
  for (const key of deps.keys) {
    const token = deps.pending.begin(key, next, current);
    if (token !== undefined) {
      tokens.set(key, token);
    }
  }
  if (tokens.size === 0) {
    return false; // a no-op set, or this toggle already has one in flight
  }
  const failAll = (): boolean => {
    let cleared = false;
    for (const [key, token] of tokens) {
      cleared = deps.pending.fail(key, token) || cleared;
    }
    return cleared;
  };
  // `state` is the ONE thing this invocation adds to the context, so `bind: { active: "state.next" }`
  // works through the existing expression grammar rather than a second spelling. `current` is carried
  // too: a command that wants a compare-and-set has the value it is replacing.
  const bindCtx: ExprContext = { ...ctx, state: { current, next } };
  const params = bindParams(target, bindCtx);
  if (params === undefined) {
    failAll();
    return false;
  }
  // `begin` has already been called, so EVERY path out of here from this point has to clear it. A
  // submit that throws — no transport, a tracker torn down mid-click — would otherwise leave the
  // control pending with nothing coming to settle it: not a lost command, a stuck control.
  let handle;
  try {
    handle = deps.tracker.submit(command.id, params as never, { timeoutMs: command.timeoutMs });
  } catch (error) {
    failAll();
    deps.onFailure?.(error instanceof Error ? error.message : 'The command could not be sent.');
    return false;
  }
  const unknownOutcome = (): void => {
    if (failAll()) {
      deps.onFailure?.(command.unknownOutcomeGuidance ?? 'The outcome of this command is unknown.');
    }
  };
  // ONE chain, with the rejection handler as `then`'s second argument rather than a `.catch()` beside
  // it. A separate `.catch` on `settled` leaves the `.then`'s OWN derived promise unhandled, which is
  // an unhandled rejection reported nowhere near the cause — the test for the rejecting tracker is
  // what surfaced that, having been written for the tracker and having caught the handler instead.
  void handle.settled.then((state) => {
    // A terminal SUCCESS deliberately does not clear pending: the command is acknowledged, but the
    // state is not the acknowledgement, and clearing here would re-enable a control still showing the
    // old value (ADR-0029 §2). Only the data clears it. A failure has no state coming at all.
    //
    // Every clear is TOKEN-scoped, and so is every notification: a terminal state that arrives after
    // the data already settled this toggle belongs to nobody, and `fail` returning false is how it
    // says so. Reporting the failure regardless would tell the user a set failed that they had
    // already watched succeed.
    if (state.phase === 'reject') {
      if (failAll()) {
        deps.onFailure?.(state.message);
      }
      return;
    }
    if (state.phase === 'timeout') {
      unknownOutcome();
      return;
    }
    // Terminal SUCCESS, and the data still owns the clear — but not forever. If the row is deleted, or
    // the server acks and never publishes, nothing is coming and the control stays visibly pending
    // with no recovery but a reload. So arm a CONFIRMATION DEADLINE: still the ADR's rule, with a
    // bound. Token-scoped, so it is a no-op once the data has agreed, the view has been torn down, or
    // a later set has taken the key.
    const schedule = deps.schedule ?? ((fn, ms) => setTimeout(fn, ms));
    schedule(
      () => {
        if (failAll()) {
          deps.onFailure?.(unconfirmedMessage(command));
        }
      },
      Math.max(command.timeoutMs, MIN_CONFIRM_MS)
    );
  }, unknownOutcome);
  return true;
}

/** The action's command target, when it has one — a data-backed toggle must. */
export function commandTargetOf(action: ActionModel): CommandTarget | undefined {
  return action.target.kind === 'command' ? action.target : undefined;
}
