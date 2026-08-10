/**
 * The TS half of the ADR-0022 dialog-block cross-language contract (#108): every case in
 * `metadata/vectors/dialogs/` is fed to {@link interpret}, asserting the shared `client`
 * expectation — the emitted `dialog.<id>.presentation` declarations (effective allowed set ∩
 * HOSTED presentations, resolved default) and the reserved-namespace filtering of app
 * `settings[]`. The Java `DialogsVectorTest` runs the SAME cases against their `server`
 * expectation (KNOWN_DIALOGS table + narrowing rules); neither side may drift from the corpus.
 *
 * NOTE the `values` arms pin HOST-GATING: slice 1 hosts only `floating`, so every emitted enum is
 * currently single-valued — the corpus arms widen as the drawer host (slice 2) and window mode
 * (slice 4) land. A case whose document the server REJECTS still runs here: the interpreter is
 * deliberately tolerant (publish-time rejection is the server's job).
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { interpret } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/dialogs'
);

interface DialogCase {
  name: string;
  metadata: Record<string, unknown>;
  client?: {
    /** Expected emitted declarations, matched by id (subset: only the listed ids are checked). */
    declarations?: { id: string; values: string[]; default: string }[];
    /** Setting ids that must NOT appear in the model (reserved-namespace filtering). */
    absentSettingIds?: string[];
  };
}

interface VectorFile {
  cases: DialogCase[];
}

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const { cases } = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;
  describe(`dialog vectors: ${file}`, () => {
    for (const c of cases) {
      it(c.name, () => {
        const model = interpret(JSON.stringify(c.metadata));
        for (const want of c.client?.declarations ?? []) {
          const declared = model.settings.find((d) => d.id === want.id);
          expect(declared, want.id).toBeDefined();
          expect(declared?.values, want.id).toEqual(want.values);
          expect(declared?.default, want.id).toBe(want.default);
        }
        for (const absent of c.client?.absentSettingIds ?? []) {
          expect(
            model.settings.find((d) => d.id === absent),
            absent
          ).toBeUndefined();
        }
      });
    }
  });
}
