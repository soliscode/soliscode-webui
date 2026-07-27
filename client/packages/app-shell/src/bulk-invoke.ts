/**
 * Per-row bulk command fan-out (ADR-0019 Phase B, B4a-2). A `command` action with `bulk: "per-row"`,
 * invoked against a multi-row selection, submits ONE command per selected row (each its own
 * {@link CommandTracker} correlation + server audit entry — there is no atomic multi-row wire form yet,
 * see the deferred array-param protocol slice). Guardrails (per the Codex design review):
 *
 * - **Snapshot at invoke** — the caller passes the rows captured when the action fired.
 * - **Preflight every row before sending any** — build + validate each row's params first; if ANY row's
 *   bind fails to resolve or a param is invalid, abort the whole group and submit nothing (no partial send).
 * - **Capped concurrency** — a bounded worker pool, so a large selection doesn't flood the command lane.
 * - **Explicit partial-failure summary** — one notification tallying succeeded / rejected / timed-out; no
 *   rollback, no automatic retry.
 */
import {
  buildCommandParams,
  type ClientNotification,
  type CommandDefinition,
} from '@soliscode/components';
import type { CommandValue } from '@soliscode/connection';
import type { CommandState, CommandTracker } from '@soliscode/data';
import { referencesRoot, type CompiledExpr, type ExprContext } from '@soliscode/expr';

/** How many per-row commands may be in flight at once (keeps a large selection off the command lane). */
const MAX_CONCURRENCY = 8;

/** The tally of a bulk fan-out's terminal outcomes. */
export interface BulkOutcome {
  total: number;
  succeeded: number;
  rejected: number;
  timedOut: number;
}

export interface BulkInvokeDeps {
  tracker: CommandTracker;
  /** Raise the summary / preflight-failure notification (the shell's notification center). */
  raise: (notification: ClientNotification) => void;
}

/**
 * Fan a command out over `rows`, one submission per row. Returns once every submission has settled (or
 * immediately, having raised a warning, if the preflight aborts). `bind` is evaluated per row against a
 * `{ ...ctx, row }` context (so `row.<col>` / `row.key` read that row); the shared `selection.*` stays.
 *
 * `expectedCount` is the number of rows the selection reports (`selection.count`). It can EXCEED
 * `rows.length` when a selected row's values aren't currently readable (scrolled out of the grid's loaded
 * window); to honour "one command per selected row" + all-or-nothing, a shortfall aborts the whole group
 * rather than silently acting on the readable subset.
 */
export async function invokeBulkPerRow(
  command: CommandDefinition,
  bind: Record<string, CompiledExpr> | undefined,
  ctx: ExprContext,
  rows: Record<string, unknown>[],
  expectedCount: number,
  deps: BulkInvokeDeps
): Promise<void> {
  if (expectedCount === 0) {
    return; // nothing selected (the enablement gate should already prevent this) — no-op, no notification
  }
  if (rows.length !== expectedCount) {
    // Some selected rows can't be read right now (off-window + uncached). Submit nothing rather than a
    // partial group the user didn't intend.
    deps.raise(
      notSubmitted(
        command,
        `${String(expectedCount - rows.length)} of ${String(expectedCount)} selected rows could not be read; scroll them into view and try again`
      )
    );
    return;
  }
  // Preflight: build every row's params up front. A single failure aborts the group (no partial send).
  const perRow: Record<string, CommandValue>[] = [];
  for (const row of rows) {
    const values: Record<string, unknown> = {};
    if (bind) {
      const rowCtx: ExprContext = { ...ctx, row };
      for (const [param, expr] of Object.entries(bind)) {
        let value: unknown;
        try {
          value = expr.eval(rowCtx);
        } catch {
          value = undefined;
        }
        if (value === undefined) {
          deps.raise(notSubmitted(command, `could not resolve '${param}' for a selected row`));
          return;
        }
        values[param] = value;
      }
    }
    const built = buildCommandParams(command.params, values);
    if (built.errors.length > 0) {
      const first = built.errors[0];
      const detail = first
        ? `${first.field}: ${first.message}`
        : 'a selected row failed validation';
      deps.raise(notSubmitted(command, detail));
      return;
    }
    perRow.push(built.params);
  }
  // One group id for the whole fan-out (#67): the N submissions carry it on their COMMAND frames so the
  // server audit trail records them as ONE user action rather than N unrelated commands.
  const groupId = crypto.randomUUID();
  deps.raise(summarize(command, await runBulk(command, deps.tracker, perRow, groupId)));
}

/** The prefill values collected for an array-bulk command, or the preflight abort to surface instead. */
export type ArrayBulkResult =
  | { ok: true; values: Record<string, unknown> }
  | { ok: false; error: ClientNotification };

/**
 * Collect the initial form values for an **array** bulk command (ADR-0019 `bulk: "array"`, #67 slice 3):
 * ONE command carrying a `list` param sourced from the current selection (vs per-row's N submissions). The
 * caller opens the command form prefilled with the result (invocation `mode: "form"`), so the user reviews
 * the collected list in the repeatable control before submitting through the normal lifecycle.
 *
 * Per bound param (keyed by the command's declared param type):
 * - a **`list`** param whose bind is **row-dependent** (`row.*`) is evaluated once per selected readable row
 *   and each row's value collected into the array (element order = selection order);
 * - a **`list`** param whose bind is **not** row-dependent (`selection.keys`) is evaluated once and must
 *   resolve to an array;
 * - a **scalar** param is evaluated once against the selection/view context (constant across the group).
 *
 * Fails closed (mirrors per-row, so a partial list never prefills): the action must bind at least one
 * `list` param (mirroring the server publish rule — else there is nothing to collect and we open nothing,
 * not a plain modal); if any list param needs per-row collection, every selected row must be readable
 * (`expectedCount` === `rows.length`); an unresolved bind, or a non-row-dependent list bind that doesn't
 * resolve to an array, aborts with a warning and opens nothing.
 */
export function collectArrayBulkValues(
  command: CommandDefinition,
  bind: Record<string, CompiledExpr> | undefined,
  ctx: ExprContext,
  rows: Record<string, unknown>[],
  expectedCount: number
): ArrayBulkResult {
  const values: Record<string, unknown> = {};
  const typeById = new Map(command.params.map((param) => [param.id, param.type]));
  // Array bulk exists to collect the selection into a list param; without one bound there is nothing to
  // collect, so fail closed rather than open an unbound modal (the server rejects this at publish too).
  if (!bind || !Object.keys(bind).some((param) => typeById.get(param) === 'list')) {
    return {
      ok: false,
      error: notSubmitted(command, 'this action binds no list param to collect the selection into'),
    };
  }
  // If any list param collects per-row, the whole selection must be readable (else a short list prefills).
  const needsRows = Object.entries(bind).some(
    ([param, expr]) => typeById.get(param) === 'list' && referencesRoot(expr, 'row')
  );
  if (needsRows && rows.length !== expectedCount) {
    return {
      ok: false,
      error: notSubmitted(
        command,
        `${String(expectedCount - rows.length)} of ${String(expectedCount)} selected rows could not be read; scroll them into view and try again`
      ),
    };
  }
  for (const [param, expr] of Object.entries(bind)) {
    if (typeById.get(param) === 'list' && referencesRoot(expr, 'row')) {
      const collected: unknown[] = [];
      for (const row of rows) {
        const value = evalSilently(expr, { ...ctx, row });
        if (value === undefined) {
          return {
            ok: false,
            error: notSubmitted(command, `could not resolve '${param}' for a selected row`),
          };
        }
        collected.push(value);
      }
      values[param] = collected;
      continue;
    }
    const value = evalSilently(expr, ctx);
    if (value === undefined) {
      return { ok: false, error: notSubmitted(command, `could not resolve '${param}'`) };
    }
    if (typeById.get(param) === 'list' && !Array.isArray(value)) {
      return { ok: false, error: notSubmitted(command, `'${param}' must resolve to a list`) };
    }
    values[param] = value;
  }
  return { ok: true, values };
}

/** Evaluate a bind expression, mapping a runtime error to undefined (an unresolved bind — the abort signal). */
function evalSilently(expr: CompiledExpr, ctx: ExprContext): unknown {
  try {
    return expr.eval(ctx);
  } catch {
    return undefined;
  }
}

/** Submit each row's params through the tracker with a bounded worker pool, tallying terminal outcomes.
 *  Every submission carries the shared `groupId` so the server audits the fan-out as one action (#67). */
async function runBulk(
  command: CommandDefinition,
  tracker: CommandTracker,
  perRow: Record<string, CommandValue>[],
  groupId: string
): Promise<BulkOutcome> {
  const outcome: BulkOutcome = { total: perRow.length, succeeded: 0, rejected: 0, timedOut: 0 };
  let next = 0;
  const worker = async (): Promise<void> => {
    for (let i = next++; i < perRow.length; i = next++) {
      const params = perRow[i];
      if (params === undefined) {
        continue;
      }
      let state: CommandState;
      try {
        state = await tracker.submit(command.id, params, { timeoutMs: command.timeoutMs, groupId })
          .settled;
      } catch {
        outcome.timedOut += 1; // an unexpected settled rejection ⇒ unknown outcome (treated as a timeout)
        continue;
      }
      if (state.phase === 'result') {
        outcome.succeeded += 1;
      } else if (state.phase === 'reject') {
        outcome.rejected += 1;
      } else {
        outcome.timedOut += 1; // 'timeout' (server / clientDeadline / disconnected)
      }
    }
  };
  const pool = Array.from({ length: Math.min(MAX_CONCURRENCY, perRow.length) }, () => worker());
  await Promise.all(pool);
  return outcome;
}

/** The preflight-abort notification: nothing was submitted, and why. */
function notSubmitted(command: CommandDefinition, reason: string): ClientNotification {
  return {
    severity: 'warning',
    title: `${command.title ?? command.id}: not submitted`,
    body: `Nothing was submitted — ${reason}.`,
  };
}

/** The post-fan-out summary notification: how many of the group's commands each terminal outcome. */
export function summarize(command: CommandDefinition, outcome: BulkOutcome): ClientNotification {
  const parts = [`${String(outcome.succeeded)} succeeded`];
  if (outcome.rejected > 0) {
    parts.push(`${String(outcome.rejected)} rejected`);
  }
  if (outcome.timedOut > 0) {
    parts.push(`${String(outcome.timedOut)} timed out`);
  }
  const allOk = outcome.succeeded === outcome.total;
  const label = command.title ?? command.id;
  return {
    severity: allOk ? 'success' : outcome.succeeded === 0 ? 'error' : 'warning',
    title: `${label}: ${String(outcome.succeeded)} of ${String(outcome.total)} submitted`,
    body: allOk
      ? `${parts.join(', ')}.`
      : `${parts.join(', ')}. Bulk actions are not retried automatically.`,
  };
}
