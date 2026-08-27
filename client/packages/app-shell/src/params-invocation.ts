import type { CommandDefinition } from '@soliscode/components';
import { fromCommandValue } from '@soliscode/components';
import type { CommandTracker } from '@soliscode/data';
import type { ExprContext } from '@soliscode/expr';

import { selectionCount, selectionKeys } from './action-context.js';
import { ACTION_PARAMS_STALE_METADATA } from './action-params-loader.js';
import type { ActionParamsLoader } from './action-params-loader.js';

/**
 * What an open parameter form captured at invocation (ADR-0029 §9) — the immutable snapshot it then
 * operates on alone.
 *
 * The consequences are the point. A selection change does not re-prefill, close or re-validate an open
 * form: a form the user has typed into must not silently change its values because a row elsewhere got
 * clicked, and one that quietly re-targeted a different selection is worse than one that is out of
 * date, because the submit button looks the same either way. An owner panel or view closing does not
 * close it either — the snapshot already holds everything the submission needs and `CommandTracker`
 * rides the connection, so discarding a half-typed order ticket because an unrelated panel closed
 * would be the worse failure.
 *
 * Because it outlives both, it must SAY what it acts on: {@link ParamsSubject}.
 */
export interface ParamsInvocation {
  command: CommandDefinition;
  /** Resolved `bind` values, with any server defaults already merged UNDER them. */
  initialValues: Record<string, unknown>;
  tracker: CommandTracker;
  subject: ParamsSubject;
  /** The table the captured keys belong to, for the §7 request. Empty for a scope that has none. */
  tableRef?: string;
  /** The scope-qualified id of the action that opened it — what §7 asks the servicer about. */
  actionId?: string;
  /**
   * A monotonic identity for THIS invocation.
   *
   * It keys the mounted form. AntD applies `initialValues` only at MOUNT, so a second invocation
   * resolving while the first dialog is still open would otherwise reuse the same form: the new
   * command's prefill would not populate and the user would be looking at the previous invocation's
   * values under the new subject — the silent re-target §9 exists to prevent, arrived at through React
   * rather than through the selection.
   */
  token: number;
}

/** The selection an invocation captured — identities, never row values. */
export interface ParamsSubject {
  keys: string[];
  count: number;
}

/**
 * Capture what an invocation acts on, ONCE, from the context it was invoked with.
 *
 * Keys, not rows: a key is an identity, while a row is a snapshot of values that were true when it was
 * read — the distinction ADR-0029 §2 already paid for once (`selection.rows` is the stale snapshot
 * that forced its amendment).
 */
export function subjectOf(ctx: ExprContext): ParamsSubject {
  const keys = selectionKeys(ctx);
  const count = selectionCount(ctx);
  if (count > 0 || keys.length > 0) {
    return { keys, count };
  }
  // No selection — but an INLINE ROW action invokes with a row-only context, and that row is exactly
  // what the form will act on. Reading only `selection.*` left those forms claiming no subject and
  // asking §7 about no keys, so the servicer could not name the instrument the user clicked.
  const rowKey = rowKeyOf(ctx);
  return rowKey === undefined ? { keys: [], count: 0 } : { keys: [rowKey], count: 1 };
}

/** The reserved `row.key` of the row an action was invoked on, when the context carries one. */
function rowKeyOf(ctx: ExprContext): string | undefined {
  const row = ctx['row'];
  if (row !== null && typeof row === 'object' && 'key' in row) {
    const { key } = row;
    if (typeof key === 'string' && key !== '') {
      return key;
    }
  }
  return undefined;
}

/** What the caller should do next. `refuse` carries the reason; `ignore` means a newer one owns it. */
export type ParamsDefaultsOutcome =
  | { kind: 'open'; values: Record<string, unknown> }
  | { kind: 'refuse'; reason: string }
  | { kind: 'ignore' };

/**
 * Resolve the values a parameter form opens on, BEFORE it opens (ADR-0029 §7/§9).
 *
 * Before, never after: §7 is fail-closed, and a form that opened and then rewrote the user's fields
 * underneath them is the failure that rule exists to prevent. So this returns what to do rather than
 * mutating an open form — a refusal opens nothing and says why.
 *
 * The four answers are deliberately distinct:
 *
 * - the command does not ask ⇒ its declared static defaults, unchanged, no round trip;
 * - the deployment does not service action parameters (`unsupported`) ⇒ the same, because that is a
 *   DEPLOYMENT FACT and not a failure — failing here would brick every action declaring the flag
 *   against an older server;
 * - the request was refused or timed out (`error`) ⇒ refuse, per surface;
 * - a newer invocation superseded this one ⇒ ignore, because that one now owns the dialog.
 */
export async function resolveParamsDefaults(
  loader: Pick<ActionParamsLoader, 'request'>,
  surfaceKey: string,
  invocation: ParamsInvocation,
  metadataVersion: string
): Promise<ParamsDefaultsOutcome> {
  if (invocation.command.defaultsFromServer !== true) {
    return { kind: 'open', values: invocation.initialValues };
  }
  if (invocation.actionId === undefined || invocation.actionId === '') {
    // The command asked for server defaults and there is no id to ask about. Opening on the static
    // defaults would answer a different question than the document asked.
    return {
      kind: 'refuse',
      reason: `${commandLabel(invocation)} asks the server for its defaults, and this invocation carries no action id to ask about.`,
    };
  }
  const result = await loader.request(surfaceKey, {
    action: invocation.actionId,
    tableRef: invocation.tableRef ?? '',
    selectionKeys: invocation.subject.keys,
    metadataVersion,
    // Empty: the shell holds no filtered-view ETag of its own, and §7 compares only a NON-EMPTY one.
    // An ETag we cannot source honestly would be a comparison against a value we made up.
    metadataEtag: '',
    timeoutMs: invocation.command.timeoutMs,
  });
  if (result === undefined) {
    return { kind: 'ignore' };
  }
  if (result.kind === 'error') {
    if (result.code === ACTION_PARAMS_STALE_METADATA) {
      // INERT, not a failure. §7 is explicit: metadata moving under a request in flight is a race,
      // not an error the user can act on — so the form opens on what the document declares, exactly
      // as it would against a server that services no action parameters. Refusing here would turn a
      // republish landing mid-click into a dead button.
      return { kind: 'open', values: invocation.initialValues };
    }
    return { kind: 'refuse', reason: `${commandLabel(invocation)}: ${result.message}` };
  }
  if (result.kind === 'unsupported') {
    return { kind: 'open', values: invocation.initialValues };
  }
  const merged: Record<string, unknown> = {};
  for (const [param, value] of Object.entries(result.defaults)) {
    const converted = fromCommandValue(value);
    if (converted !== undefined) {
      merged[param] = converted;
    }
  }
  // A resolved `bind` is the DOCUMENT'S instruction and outranks a server default. The user has not
  // typed yet, so there is nothing else to outrank — and once they have, nothing rewrites the form.
  return { kind: 'open', values: { ...merged, ...invocation.initialValues } };
}

function commandLabel(invocation: ParamsInvocation): string {
  return invocation.command.title ?? invocation.command.id;
}
