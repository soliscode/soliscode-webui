/**
 * Grammar vector runner: every case in `vectors/expressions.json` pins one grammar/semantics fact, so the
 * evaluator can't drift. `{value}` asserts the raw eval; `{bool}` asserts the guard coercion (incl. the
 * fail-closed runtime-error→false rule); `{parseError}` asserts `compile` throws at parse time.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { compile, ExprParseError, type ExprContext } from './index.js';

const VECTOR_DIR = join(dirname(fileURLToPath(import.meta.url)), '../vectors');

interface ExprCase {
  name: string;
  expr: string;
  ctx?: ExprContext;
  value?: unknown;
  bool?: boolean;
  parseError?: boolean;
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
        const compiled = compile(c.expr);
        const ctx = c.ctx ?? {};
        if (c.bool !== undefined) {
          expect(compiled.bool(ctx)).toBe(c.bool);
        } else {
          expect(compiled.eval(ctx)).toEqual(c.value);
        }
      });
    }
  });
}
