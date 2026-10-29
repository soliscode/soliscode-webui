/**
 * Submitting one command with no form, and reporting what happened (ADR-0029 §9b, #148 slice 4).
 *
 * There were already THREE form-less submit paths before this slice — the dropdown's pick
 * (`choice-invoke.ts`), the toggle (`toggle-invoke.ts`) and the per-row bulk fan-out
 * (`bulk-invoke.ts`) — and `mode: "submit"` would have been a fourth. They all end the same way: one
 * `tracker.submit`, then a terminal to describe. That ending lives here now, so a fix to it is a fix
 * to all of them.
 *
 * **Field errors are flattened, not dropped.** A form maps a REJECT's `field_errors` onto the inputs
 * they name (forms.md T5); with no form they had nowhere to go, and every one of those three paths
 * quietly reported only the top-level message. A user told "rejected" with no reason, when the server
 * sent one per field, is being shown less than arrived.
 */
import { buildCommandParams, type CommandDefinition } from '@soliscode/components';
import type { CommandFieldErrorData } from '@soliscode/connection';
import type { CommandState, CommandTracker } from '@soliscode/data';

export interface SubmitReportDeps {
  tracker: Pick<CommandTracker, 'submit'>;
  /** Surfaced when the command is rejected or times out. Success is silent — the data says it. */
  onFailure?: (message: string) => void;
}

/**
 * Build, submit, and report a non-success terminal through `onFailure`.
 *
 * `values` are RAW resolved bind values — what an action expression evaluates to. They are converted
 * here through `buildCommandParams`, the same declaration-driven conversion the form and the bulk
 * preflight use: the tracker's carrier is `CommandValue` (int64 as bigint, decimal as string), and a
 * raw `1` is not one. The three form-less paths that predate this one each cast the raw map with
 * `as never` at the submit call, which types clean and produces a command the worker encoder cannot
 * encode — so the conversion belongs HERE, where every one of them now passes through.
 *
 * A value the command's own declaration rejects is reported and NOT sent, the same all-or-nothing
 * rule the bulk preflight uses.
 *
 * Returns whether a command was actually sent; a transport refusal is reported, not thrown.
 */
export function submitAndReport(
  command: CommandDefinition,
  values: Record<string, unknown>,
  deps: SubmitReportDeps
): boolean {
  const started = submitCommand(command, values, deps.tracker);
  if (!started.sent) {
    deps.onFailure?.(started.message);
    return false;
  }
  void started.settled.then((terminal) => {
    if (terminal.kind !== 'done') {
      deps.onFailure?.(terminal.message);
    }
  });
  return true;
}

/** How a sent command ended: its result, a rejection (one line), or an unknown outcome (the guidance). */
export type SubmitTerminal =
  | { readonly kind: 'done' }
  | { readonly kind: 'refused'; readonly message: string }
  | { readonly kind: 'unknown'; readonly message: string };

/** Whether a command went out, and if so how it will end (never a rejected promise). */
export type SubmitStart =
  | { readonly sent: false; readonly message: string }
  | { readonly sent: true; readonly settled: Promise<SubmitTerminal> };

/**
 * The one form-less send (#148 slice 4; ADR-0048 D3): convert `values` through the command's own
 * declaration, refuse to send what it rejects, submit through the tracker, and describe the terminal.
 * `submitAndReport` and a pack panel's `ctx.commands.send` both run it, so a fix here reaches both.
 */
export function submitCommand(
  command: CommandDefinition,
  values: Record<string, unknown>,
  tracker: Pick<CommandTracker, 'submit'>
): SubmitStart {
  const built = buildCommandParams(command.params, values);
  if (built.errors.length > 0) {
    const first = built.errors[0];
    return {
      sent: false,
      message: first
        ? `${first.field}: ${first.message}`
        : 'the command could not be built from this context',
    };
  }
  let handle;
  try {
    handle = tracker.submit(command.id, built.params, { timeoutMs: command.timeoutMs });
  } catch (error) {
    return {
      sent: false,
      message: error instanceof Error ? error.message : 'The command could not be sent.',
    };
  }
  const unknown: SubmitTerminal = {
    kind: 'unknown',
    message: command.unknownOutcomeGuidance ?? 'The outcome of this command is unknown.',
  };
  // One chain, rejection as `then`'s second argument — a separate `.catch` would leave the `.then`'s
  // own derived promise unhandled, which is an unhandled rejection reported nowhere near its cause.
  const settled = handle.settled.then(
    (state): SubmitTerminal => {
      if (state.phase === 'reject') {
        return { kind: 'refused', message: rejectionText(state) };
      }
      if (state.phase === 'timeout') {
        return unknown;
      }
      return { kind: 'done' };
    },
    () => unknown
  );
  return { sent: true, settled };
}

/**
 * A rejection as one line of prose: the top-level message, then every field error that named a field.
 *
 * The server sent them because they say WHICH input is wrong. Without a form to attach them to, the
 * only way to keep that is to say it — "rejected" alone asks the user to guess at information that
 * already arrived.
 */
export function rejectionText(state: Extract<CommandState, { phase: 'reject' }>): string {
  // EVERY entry, including one that names no field. The form path surfaces an unmatched error rather
  // than dropping it, and a blank-field detail can be the only useful reason in the reply — filtering
  // it out would hide exactly the case that has nowhere else to go.
  const fields = state.fieldErrors.map((e: CommandFieldErrorData) =>
    e.field === '' ? e.message : `${e.field}: ${e.message}`
  );
  if (fields.length === 0) {
    return state.message;
  }
  // A reject can carry field errors and a blank top-level message; joining an empty one would leave a
  // leading separator in front of the only text there is.
  return state.message === '' ? fields.join('; ') : `${state.message} (${fields.join('; ')})`;
}
