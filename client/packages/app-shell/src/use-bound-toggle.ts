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
 * stringify to `[object Object]` and filter for a row that does not exist — and a subscription that
 * quietly matches nothing looks exactly like a row whose value is false.
 *
 * **A number outside the safe-integer range is refused**, not rounded. An `int64` key decodes to a
 * `number`, so `9007199254740993` has already become `…992` by the time it gets here; sending that as
 * a filter value asks about a DIFFERENT row, and the toggle would then confidently show — and set —
 * the wrong one. Unknown is the only honest answer, and `row.key` (a string) is the identity such a
 * table should be keyed by anyway.
 */
function scalarKey(value: unknown): string[] | undefined {
  if (typeof value === 'string') {
    return [value];
  }
  if (typeof value === 'number') {
    return Number.isSafeInteger(value) || !Number.isInteger(value) ? [String(value)] : undefined;
  }
  if (typeof value === 'boolean' || typeof value === 'bigint') {
    return [String(value)];
  }
  return undefined;
}

/** The `state.table` source of an action, when it has one. */
function boundStateOf(
  action: ActionModel
): Extract<ActionModel['state'], { kind: 'table' }> | undefined {
  return action.state?.kind === 'table' ? action.state : undefined;
}

/**
 * A signature over only the parts of a context a KEY expression can legitimately read.
 *
 * Stringifying the whole context was both wasteful and wrong: `selection.rows` is the largest thing
 * in it and can never be a key (the ADR forbids it, and both sides reject it at publish), so every
 * data rebind that refreshed the selection snapshot would churn this memo for a value no key can
 * depend on.
 *
 * A context this cannot serialise yields `undefined`, which — unlike the empty string a first version
 * returned — is not equal to itself as a memo dependency in the sense that matters: the caller treats
 * it as "no signature" and recomputes. Returning a STABLE fallback meant later changes never
 * recomputed at all, the opposite of what its own comment claimed.
 */
function ctxSignature(ctx: ExprContext): string | undefined {
  const selection = ctx['selection'];
  const keys =
    selection !== null && typeof selection === 'object' && 'keys' in selection
      ? selection.keys
      : undefined;
  try {
    return JSON.stringify([ctx['app'], ctx['panel'], ctx['view'], ctx['row'], keys]);
  } catch {
    return undefined;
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
  const renderCount = useRef(0);
  renderCount.current += 1;
  const renders = (): number => renderCount.current;
  const [, bump] = useReducer((n: number) => n + 1, 0);
  const observerRef = useRef<BoundToggleObserver | undefined>(undefined);

  // The subject set is recomputed on every render — it is a handful of expression evaluations against
  // the surface's own context, and it has to track a selection that changes underneath it.
  const signature = ctxSignature(ctx);
  const keys = useMemo(
    () => (bound && connection ? subjectKeys(bound.key, ctx) : []),
    // `ctx` is rebuilt per render by every surface, so it cannot itself be a dependency without
    // defeating the memo entirely; a signature over the parts a key may read is the honest one.
    // An UNSERIALISABLE context signs as `undefined`, and `useMemo` treats that like any other
    // changed dependency only when it differs — so the render counter beside it forces the recompute
    // that "cannot memoize this" actually means.
    [bound, connection, signature, signature === undefined ? renders() : 0]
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
