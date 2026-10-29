/**
 * The cross-language roots fixture (#299, ADR-0048 D2): the same
 * `metadata/vectors/expr-roots/roots.json` the Java `ExprRootsVectorTest` runs, pinning `rootsOf` and
 * `memberPathsOf` against `ExprParser.rootsOf` / `membersOf`, which the server's publish check uses.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { compile, memberPathsOf, rootsOf } from './index.js';

interface RootsCase {
  readonly name: string;
  readonly expr: string;
  readonly roots: readonly string[];
  readonly members: Readonly<Record<string, readonly string[] | null>>;
}

const FILE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/expr-roots/roots.json'
);
const { cases } = JSON.parse(readFileSync(FILE, 'utf8')) as { cases: RootsCase[] };

describe('expr roots vectors', () => {
  it('is populated', () => {
    expect(cases.length).toBeGreaterThanOrEqual(20);
  });
  for (const c of cases) {
    it(c.name, () => {
      const expr = compile(c.expr);
      expect(rootsOf(expr)).toEqual(c.roots);
      for (const [root, expected] of Object.entries(c.members)) {
        const got = memberPathsOf(expr, root);
        expect(got === undefined ? null : [...got].sort()).toEqual(expected);
      }
    });
  }
});
