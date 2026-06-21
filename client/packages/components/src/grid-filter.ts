/**
 * The client-side structured user filter (tables.md T8): a conjunction (AND) of per-column clauses,
 * the shape the grid's per-column controls build. It is persisted in panel view state (so chips +
 * controls restore) and serialized to the wire JSON string the server's filter codec parses — the
 * server is the only evaluator. Keep the op set + JSON shape in lockstep with the Java `FilterSpec` /
 * `FilterCodec`.
 */
export type GridFilterOp = 'eq' | 'neq' | 'contains' | 'lt' | 'lte' | 'gt' | 'gte' | 'in';

export interface GridFilterClause {
  column: string;
  op: GridFilterOp;
  /** String-encoded value(s); a scalar op uses one, `in` uses ≥1. Typed-parsed server-side per column. */
  values: string[];
}

export interface GridFilter {
  /** Per-column clauses, ANDed (the filter row, T8). */
  clauses: GridFilterClause[];
  /** Full-text search clauses, ORed and intersected with {@link clauses} (the search box, T9). */
  anyOf?: GridFilterClause[];
}

const OPS: ReadonlySet<string> = new Set<GridFilterOp>([
  'eq',
  'neq',
  'contains',
  'lt',
  'lte',
  'gt',
  'gte',
  'in',
]);

/**
 * Serialize to the wire JSON the server parses (`{"v":1,"all":[{col,op,values}]}`). An empty filter
 * serializes to `''` — the empty string is the no-filter sentinel on the wire.
 */
export function serializeFilter(filter: GridFilter | undefined): string {
  const anyOf = filter?.anyOf ?? [];
  if (!filter || (filter.clauses.length === 0 && anyOf.length === 0)) {
    return '';
  }
  const wire: { v: number; all: unknown[]; any?: unknown[] } = {
    v: 1,
    all: filter.clauses.map((c) => ({ col: c.column, op: c.op, values: c.values })),
  };
  if (anyOf.length > 0) {
    wire.any = anyOf.map((c) => ({ col: c.column, op: c.op, values: c.values }));
  }
  return JSON.stringify(wire);
}

/**
 * Defensively parse a persisted {@link GridFilter} from untrusted view-state JSON, dropping malformed
 * clauses (an unknown op, a missing/empty column, non-string values). Returns undefined when nothing
 * usable remains — so a corrupt or schema-stale persisted filter can't wedge the panel.
 */
export function parseGridFilter(value: unknown): GridFilter | undefined {
  if (typeof value !== 'object' || value === null) {
    return undefined;
  }
  const rawClauses = (value as { clauses?: unknown }).clauses;
  if (!Array.isArray(rawClauses)) {
    return undefined;
  }
  const clauses: GridFilterClause[] = [];
  for (const raw of rawClauses) {
    if (typeof raw !== 'object' || raw === null) {
      continue;
    }
    const column = (raw as { column?: unknown }).column;
    const op = (raw as { op?: unknown }).op;
    const rawValues = (raw as { values?: unknown }).values;
    if (typeof column !== 'string' || column === '' || typeof op !== 'string' || !OPS.has(op)) {
      continue;
    }
    if (!Array.isArray(rawValues)) {
      continue;
    }
    const values = rawValues.filter((v): v is string => typeof v === 'string');
    if (values.length === 0) {
      continue;
    }
    // Arity: every scalar op takes exactly one value; only `in` is multi-valued. A multi-value scalar
    // clause would be rejected by the server codec, so drop it here rather than serialize it back out.
    if (op !== 'in' && values.length !== 1) {
      continue;
    }
    clauses.push({ column, op: op as GridFilterOp, values });
  }
  return clauses.length > 0 ? { clauses } : undefined;
}
