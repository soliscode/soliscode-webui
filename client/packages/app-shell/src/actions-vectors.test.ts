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

import { interpret } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/actions-framework'
);

interface ActionCase {
  name: string;
  metadata: Record<string, unknown>;
  client: { actionIds: string[] };
}

interface VectorFile {
  cases: ActionCase[];
}

const LEGACY_MENU_PREFIX = 'legacy-menu:';

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const doc = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;

  describe(`actions vectors: ${file}`, () => {
    for (const c of doc.cases) {
      it(c.name, () => {
        const model = interpret(JSON.stringify(c.metadata));
        const globalIds = model.actions
          .all()
          .map((a) => a.id)
          .filter((id) => !id.startsWith(LEGACY_MENU_PREFIX));
        expect(globalIds).toEqual(c.client.actionIds);
      });
    }
  });
}
