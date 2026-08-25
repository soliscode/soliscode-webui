/**
 * Binding a **bound** toggle to a surface (ADR-0029 §2, #148 slice 1b-2).
 *
 * `createBoundToggleObserver` owns the subscription and the generation rule; this owns the part that
 * is per-surface — resolving the key expression against *this* surface's context into a subject set,
 * and re-rendering when the observation moves.
 *
 * **One observer per surface instance, not per action and not shared.** Two surfaces showing the same
 * action get two subscriptions: sharing is an optimization, not a semantic requirement, and a shared
 * observer would have to reconcile two subject sets that are only incidentally equal.
 */
import type { ConnectionClient } from '@soliscode/connection';
import type { CompiledExpr, ExprContext } from '@soliscode/expr';
import { useEffect, useMemo, useReducer, useRef } from 'react';

import {
  createBoundToggleObserver,
  type BoundState,
  type BoundToggleObserver,
} from './bound-toggle.js';
import type { ActionModel } from './interpreter.js';

/**
 * Resolve a key expression to the subject keys it names.
 *
 * A scalar names one subject, a list names many — `selection.keys` yields an array the same way
 * `bulk: "array"` already binds it. Anything unresolvable yields **no** subjects, which the observer
 * reports as unknown; that is the fail-closed direction, because a toggle over a subject set it could
 * not compute must not answer as though it had.
 */
export function subjectKeys(key: CompiledExpr, ctx: ExprContext): string[] {
  let value: unknown;
  try {
    value = key.eval(ctx);
  } catch {
    return [];
  }
  if (Array.isArray(value)) {
    // A list with ANY unusable element resolves to nothing. Dropping the bad ones would silently
    // narrow the question — the toggle would answer about a subset and look determinate doing it.
    const keys: string[] = [];
    for (const element of value) {
      const one = scalarKey(element);
      if (one === undefined) {
        return [];
      }
      keys.push(...one);
    }
    return keys;
  }
  return scalarKey(value) ?? [];
}

/**
 * One key, or `undefined` when the value cannot be a key.
 *
 * A row key is a scalar on the wire, so only a string/number/boolean can name one. An object would
 * stringify to `[object Object]` and filter for a row that does not exist — a subscription that
 * quietly matches nothing looks exactly like a row whose value is false.
 */
function scalarKey(value: unknown): string[] | undefined {
  if (typeof value === 'string') {
    return [value];
  }
  if (typeof value === 'number' || typeof value === 'boolean' || typeof value === 'bigint') {
    return [String(value)];
  }
  return undefined;
}

/** The `state.table` source of an action, when it has one. */
export function boundStateOf(
  action: ActionModel
): Extract<ActionModel['state'], { kind: 'table' }> | undefined {
  return action.state?.kind === 'table' ? action.state : undefined;
}

/** A stable signature for a surface context, so a rebuilt-but-equal one does not churn the memo. */
function ctxSignature(ctx: ExprContext): string {
  try {
    return JSON.stringify(ctx);
  } catch {
    return ''; // a cyclic context is not memoizable — fall back to "always recompute"
  }
}

export interface BoundToggleBinding {
  /** The aggregate over this surface's subjects; `'mixed'` when they disagree, `undefined` unknown. */
  state: BoundState;
  /** The subject keys the surface resolved — the identity a pending entry is keyed by. */
  keys: string[];
}

/**
 * Observe a bound toggle for one surface. Returns `undefined` for any action that is not one, so a
 * caller can hold the hook unconditionally (hooks cannot be conditional) while the action varies.
 */
export function useBoundToggle(
  action: ActionModel,
  ctx: ExprContext,
  connection: Pick<ConnectionClient, 'subscribe'> | undefined
): BoundToggleBinding | undefined {
  const bound = boundStateOf(action);
  const [, bump] = useReducer((n: number) => n + 1, 0);
  const observerRef = useRef<BoundToggleObserver | undefined>(undefined);

  // The subject set is recomputed on every render — it is a handful of expression evaluations against
  // the surface's own context, and it has to track a selection that changes underneath it.
  const keys = useMemo(
    () => (bound && connection ? subjectKeys(bound.key, ctx) : []),
    // `ctx` is rebuilt per render by every surface, so it cannot itself be a dependency without
    // defeating the memo entirely; its SERIALISED FORM is the honest key — what actually changes is
    // the selection inside it.
    [bound, connection, ctxSignature(ctx)]
  );

  useEffect(() => {
    if (!bound || !connection) {
      return;
    }
    const observer = createBoundToggleObserver({
      connection,
      table: bound.table,
      keyColumn: bound.keyColumn,
      column: bound.column,
    });
    observerRef.current = observer;
    const off = observer.subscribe(bump);
    return () => {
      off();
      observer.dispose();
      observerRef.current = undefined;
    };
  }, [bound, connection]);

  useEffect(() => {
    observerRef.current?.setSubjects(keys);
  }, [keys]);

  if (!bound) {
    return undefined;
  }
  return { state: observerRef.current?.aggregate(), keys };
}
