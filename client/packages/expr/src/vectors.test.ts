/**
 * Grammar vector runner: every case in the shared `metadata/vectors/expr/` fixture pins one
 * grammar/semantics fact, so the evaluator can't drift. `{value}` asserts the raw eval; `{bool}` asserts
 * the guard coercion (incl. the fail-closed runtime-error→false rule); `{parseError}` asserts `compile`
 * throws at parse time.
 *
 * The fixture is CROSS-LANGUAGE (ADR-0019 B5b-2, ADR-0055 D3): the Java `ExprVectorTest` pins the
 * server's parse-check against this parser, and `ExprEvalVectorTest` asserts every `value`/`bool` case
 * against the Java evaluator too, except a `clientOnly` case (the one narrower Java contract). A `budget`
 * case compiles in the command-rule budget mode; `budgetExhausted` asserts the budget error, from both
 * `eval` and `bool`, naming the `root.member` read (or `null` for a concatenation).
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { compile, ExprBudgetError, ExprParseError, type ExprContext } from './index.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/expr'
);

interface ExprCase {
  name: string;
  expr: string;
  ctx?: ExprContext;
  value?: unknown;
  bool?: boolean;
  parseError?: boolean;
  budget?: boolean;
  budgetExhausted?: string | null;
}

/** The fixture's `$repeat` / `$repeatList` forms, expanded, so a case can name a 4097-unit string. */
function expand(value: unknown): unknown {
  if (Array.isArray(value)) {
    return value.map(expand);
  }
  if (typeof value !== 'object' || value === null) {
    return value;
  }
  const record = value as Record<string, unknown>;
  const repeat = record['$repeat'] as [string, number] | undefined;
  if (repeat !== undefined) {
    return repeat[0].repeat(repeat[1]);
  }
  const repeatList = record['$repeatList'] as [string, number] | undefined;
  if (repeatList !== undefined) {
    return Array.from({ length: repeatList[1] }, () => repeatList[0]);
  }
  return Object.fromEntries(Object.entries(record).map(([k, v]) => [k, expand(v)]));
}

function budgetErrorOf(run: () => unknown): ExprBudgetError {
  try {
    run();
  } catch (e) {
    if (e instanceof ExprBudgetError) {
      return e;
    }
    throw e;
  }
  throw new Error('expected the budget to be exhausted');
}

interface VectorFile {
  cases: ExprCase[];
}

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const doc = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;

  describe(`expr vectors: ${file}`, () => {
    for (const c of doc.cases) {
      it(c.name, () => {
        if (c.parseError === true) {
          expect(() => compile(c.expr)).toThrow(ExprParseError);
          return;
        }
        const compiled = compile(c.expr, { budget: c.budget === true });
        const ctx = expand(c.ctx ?? {}) as ExprContext;
        if (c.budgetExhausted !== undefined) {
          expect(budgetErrorOf(() => compiled.eval(ctx)).readAs).toBe(c.budgetExhausted);
          expect(budgetErrorOf(() => compiled.bool(ctx)).readAs).toBe(c.budgetExhausted);
        } else if (c.bool !== undefined) {
          expect(compiled.bool(ctx)).toBe(c.bool);
        } else {
          expect(compiled.eval(ctx)).toEqual(c.value);
        }
      });
    }
  });
}
