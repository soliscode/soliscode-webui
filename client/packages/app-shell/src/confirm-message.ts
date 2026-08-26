import type { ExprContext } from '@soliscode/expr';

/**
 * A `confirm` message's placeholders (ADR-0029 §9b) — resolved by LOOKUP, never evaluated.
 *
 * A confirm is UI copy shown in front of an irreversible action, so it deliberately is not
 * `@soliscode/expr`: an evaluator inside a sentence makes `{a + b}` legal, adds a runtime-error
 * surface exactly where the user is least able to absorb one, and gives a reviewer a second language
 * to read. Three shapes, all lookups:
 *
 * - `{selection.count}` — how many rows the invocation captured
 * - `{row.key}` — the row's primary key, where the action has a row context
 * - `{row.<column-id>}` — that row's value for a column
 *
 * `row.*` is only meaningful where the action HAS a row: a view-scope multi-select confirm asks about
 * `{selection.count}`, never about an arbitrary row of the selection. Publish rejects a placeholder
 * this could not resolve statically; a permitted one that is missing at runtime **aborts the
 * invocation** rather than rendering as a literal `{selection.cont}` to someone about to say yes.
 */
const PLACEHOLDER = /\{([^{}]*)\}/g;

/** Placeholder names the grammar allows at all — the publish check and the runtime share this. */
export function isKnownPlaceholder(name: string): boolean {
  return name === 'selection.count' || name === 'row.key' || /^row\.[A-Za-z0-9_-]+$/.test(name);
}

/** Every placeholder a message declares, in order, including repeats. */
export function placeholdersOf(message: string): string[] {
  return [...message.matchAll(PLACEHOLDER)].map((m) => m[1] ?? '');
}

export type ConfirmResolution =
  | { kind: 'ok'; message: string }
  /** A permitted placeholder had no value here — abort, do not submit, do not show a broken sentence. */
  | { kind: 'unresolved'; placeholder: string };

/**
 * Resolve a confirm message against the invocation context.
 *
 * Fails closed on the FIRST unresolvable placeholder. The alternative — dropping it, or rendering the
 * brace text — asks the user to confirm a sentence the author did not write, which is worse than not
 * asking at all when the next thing that happens is a command.
 */
export function resolveConfirmMessage(message: string, ctx: ExprContext): ConfirmResolution {
  let unresolved: string | undefined;
  const out = message.replace(PLACEHOLDER, (whole, rawName: string) => {
    const name = rawName.trim();
    const value = lookup(name, ctx);
    if (value === undefined) {
      unresolved ??= name;
      return whole;
    }
    return value;
  });
  return unresolved === undefined
    ? { kind: 'ok', message: out }
    : { kind: 'unresolved', placeholder: unresolved };
}

function lookup(name: string, ctx: ExprContext): string | undefined {
  if (name === 'selection.count') {
    const selection = ctx['selection'];
    if (selection !== null && typeof selection === 'object' && 'count' in selection) {
      const { count } = selection;
      if (typeof count === 'number') {
        return String(count);
      }
    }
    return undefined;
  }
  if (!name.startsWith('row.')) {
    return undefined;
  }
  const row = ctx['row'];
  if (row === null || typeof row !== 'object') {
    return undefined;
  }
  const field: unknown = (row as Record<string, unknown>)[name.slice('row.'.length)];
  // `null` is a VALUE the row genuinely holds, and "null" is not a word to put in a confirm sentence.
  // Only a present, renderable SCALAR resolves; anything else aborts rather than stringifying into
  // `[object Object]` in front of someone about to confirm a command.
  if (typeof field === 'string') {
    return field;
  }
  if (typeof field === 'number' || typeof field === 'boolean' || typeof field === 'bigint') {
    return String(field);
  }
  return undefined;
}
