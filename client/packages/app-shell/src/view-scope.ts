import type { GridFilterClause } from '@soliscode/components';

import type { TableParamModel, ViewParam } from './interpreter.js';

/**
 * How a view's declared params split between the two channels (ADR-0035 §1).
 *
 * `params` say WHICH DATA EXISTS and must reach the source; `clauses` narrow data that already does
 * and are re-applied by the view engine. Sending a source param as a clause is how a scope ends up
 * applied on the server and never on the source — the table is filtered to rows that were never
 * loaded, which renders empty and explains nothing.
 */
export interface ViewScope {
  /** Filter clauses for params that are NOT source params — the pre-ADR-0035 behaviour, unchanged. */
  clauses: GridFilterClause[];
  /** Source params, keyed by the param's ID: the name the SOURCE knows it by. */
  params: Record<string, string>;
}

/**
 * Split a view's param values into the two channels, or `undefined` when the view is UNSET.
 *
 * <p>`undefined` means a declared param has no value yet. That is not a broader query — a view scoped
 * to nothing in particular would show every directory at once — so the caller must not subscribe.
 *
 * <p>**The join is on the COLUMN, never the name.** A view param is keyed by an author-chosen name
 * and declares which column it scopes; a table param's column defaults to its id but need not equal
 * it. Matching on the name would silently leave a view param called `process` that scopes `pid` as a
 * filter clause, and the source would never be told what to load — a scope that looks applied and is
 * not, which is exactly the failure this whole issue keeps producing.
 */
export function splitViewScope(
  declared: Readonly<Record<string, ViewParam>>,
  values: Readonly<Record<string, string | undefined>>,
  sourceParams: readonly TableParamModel[] | undefined
): ViewScope | undefined {
  const byColumn = new Map((sourceParams ?? []).map((p) => [p.column, p]));
  const clauses: GridFilterClause[] = [];
  const params: Record<string, string> = {};
  for (const [name, param] of Object.entries(declared)) {
    const value = values[name];
    if (value === undefined) {
      return undefined;
    }
    const source = byColumn.get(param.scopes);
    if (source === undefined) {
      clauses.push({ column: param.scopes, op: 'eq', values: [value] });
    } else {
      params[source.id] = value;
    }
  }
  return { clauses, params };
}
