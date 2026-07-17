/**
 * The TS half of the ADR-0019 Phase A actions[] + chrome cross-language contract (#65): every case in
 * `metadata/vectors/actions-framework/` is fed to {@link interpret}, asserting the shared `client`
 * expectation — the *global* action ids (excluding `legacy-menu:` lowered ones) the Phase-A interpreter
 * keeps, in order. The Java `ActionsVectorTest` runs the SAME cases against their `server` expectation;
 * neither side may drift from the corpus.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { interpret, type ActionScope } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/actions-framework'
);

interface ActionCase {
  name: string;
  metadata: Record<string, unknown>;
  client: {
    /** Global (metadata `actions[]`) action ids the interpreter keeps, in order. */
    actionIds: string[];
    /** Optional: the `legacy-menu:` ids lowered from `menus[]`, in order (separators skipped). */
    menuActionIds?: string[];
    /** Optional: expected default of each `chrome.<container>.labelStyle` emitted setting. */
    chrome?: Record<string, string>;
    /** Optional: ids the interpreter keeps at a given non-global scope (`atScope`), in order. */
    scopedActions?: { scope: ActionScope; ids: string[] }[];
  };
}

interface VectorFile {
  cases: ActionCase[];
}

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const doc = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;

  describe(`actions vectors: ${file}`, () => {
    for (const c of doc.cases) {
      it(c.name, () => {
        const model = interpret(JSON.stringify(c.metadata));
        expect(model.actions.atScope({ kind: 'global' }).map((a) => a.id)).toEqual(
          c.client.actionIds
        );
        if (c.client.menuActionIds !== undefined) {
          expect(model.actions.atScope({ kind: 'menu' }).map((a) => a.id)).toEqual(
            c.client.menuActionIds
          );
        }
        if (c.client.chrome !== undefined) {
          for (const [container, expected] of Object.entries(c.client.chrome)) {
            const decl = model.settings.find((s) => s.id === `chrome.${container}.labelStyle`);
            expect(decl?.default, `chrome.${container}.labelStyle default`).toBe(expected);
          }
        }
        if (c.client.scopedActions !== undefined) {
          for (const { scope, ids } of c.client.scopedActions) {
            expect(
              model.actions.atScope(scope).map((a) => a.id),
              `atScope ${scope.kind}`
            ).toEqual(ids);
          }
        }
      });
    }
  });
}
