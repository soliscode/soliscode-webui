/**
 * The TS half of the ADR-0023 topbar-pin cross-language contract (#109): every case in
 * `metadata/vectors/pins/` is fed to {@link interpret}, asserting the shared `client`
 * expectation — the emitted `chrome.topbar.pins` DEFAULT (metadataVersion-gated, invalid
 * entries dropped defensively), the framework-only `action` drop, and the framework Appearance
 * emissions. The Java `PinsVectorTest` runs the SAME cases against their `server` expectation
 * (pins validation + the action-type fence) — neither side may drift from the corpus.
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { interpret } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/pins'
);

interface PinsCase {
  name: string;
  metadata: Record<string, unknown>;
  client?: {
    /** Expected parsed value of the emitted `chrome.topbar.pins` declaration's default. */
    pinsDefault?: string[];
    /** Setting ids that must NOT appear in the model (the action-type drop). */
    absentSettingIds?: string[];
    /** Spot-checks on emitted declarations, matched by id. */
    declarations?: { id: string; type?: string; widget?: string; hidden?: boolean }[];
  };
}

interface VectorFile {
  cases: PinsCase[];
}

for (const file of readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'))) {
  const { cases } = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;
  describe(`pin vectors: ${file}`, () => {
    for (const c of cases) {
      it(c.name, () => {
        const model = interpret(JSON.stringify(c.metadata));
        if (c.client?.pinsDefault) {
          const decl = model.settings.find((d) => d.id === 'chrome.topbar.pins');
          expect(decl).toBeDefined();
          expect(JSON.parse(decl?.default as string)).toEqual(c.client.pinsDefault);
          expect(decl?.ui?.hidden).toBe(true); // never a raw text row
        }
        for (const absent of c.client?.absentSettingIds ?? []) {
          expect(
            model.settings.find((d) => d.id === absent),
            absent
          ).toBeUndefined();
        }
        for (const want of c.client?.declarations ?? []) {
          const declared = model.settings.find((d) => d.id === want.id);
          expect(declared, want.id).toBeDefined();
          if (want.type !== undefined) {
            expect(declared?.type, want.id).toBe(want.type);
          }
          if (want.widget !== undefined) {
            expect(declared?.ui?.widget, want.id).toBe(want.widget);
          }
          if (want.hidden !== undefined) {
            expect(declared?.ui?.hidden ?? false, want.id).toBe(want.hidden);
          }
        }
      });
    }
  });
}
