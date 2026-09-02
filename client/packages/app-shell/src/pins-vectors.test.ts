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

import { parseAppModel } from './interpreter.js';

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
    /**
     * Expected default of any `chrome.<container>.pins` declaration (ADR-0029 §6), by container.
     * An explicit `null` asserts the declaration is NOT emitted at all — which is what a =<1.8
     * document must do, and the only way to tell "emitted empty" from "not emitted".
     */
    pinsDefaults?: Record<string, string[] | null>;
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
        const model = parseAppModel(JSON.stringify(c.metadata));
        if (c.client?.pinsDefault) {
          const decl = model.settings.find((d) => d.id === 'chrome.topbar.pins');
          expect(decl).toBeDefined();
          expect(JSON.parse(decl?.default as string)).toEqual(c.client.pinsDefault);
          expect(decl?.ui?.hidden).toBe(true); // never a raw text row
        }
        for (const [container, expected] of Object.entries(c.client?.pinsDefaults ?? {})) {
          const decl = model.settings.find((d) => d.id === `chrome.${container}.pins`);
          if (expected === null) {
            expect(decl, `chrome.${container}.pins must not be emitted`).toBeUndefined();
            continue;
          }
          expect(decl, `chrome.${container}.pins`).toBeDefined();
          expect(JSON.parse(decl?.default as string), `chrome.${container}.pins`).toEqual(expected);
          expect(decl?.ui?.hidden).toBe(true);
          // The two action-only lists are APP-SCOPE ONLY: a global list is shared across apps and
          // these hold nothing app-invariant (ADR-0029 §6).
          if (container !== 'topbar') {
            expect(decl?.scopes).toEqual(['app']);
          }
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
