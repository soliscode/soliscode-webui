import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { ThemeEngine, isTokenValue } from '@soliscode/theme';
import { describe, expect, it } from 'vitest';

import { parseAppModel } from './interpreter.js';

// The TS half of the app-theme token-graph cross-language contract (#88), run through the REAL client
// pipeline the server mirrors: parseAppModel() normalizes the raw themes[] entry (interpretThemes: strRecord
// empty-drop, top-level series else ref.series) and ThemeEngine.registerThemes aliases (alias.ts) + trial-flattens it. A
// token-reference cycle (color OR density) is fail-closed — the theme is SKIPPED, never registered — while
// an unresolved reference is TOLERATED (registered; the ref flattens to ''). The SAME cases are asserted
// server-side by ThemesVectorTest; neither side may drift from this corpus.
const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/themes/validation-cases-v1.json'
);

interface ThemeCase {
  name: string;
  theme: { id: string; kind?: string; [k: string]: unknown };
  client: { throws?: boolean; resolvesEmpty?: string[] };
}

/** Run a raw themes[] entry through the real interpret → register path and report if it was skipped. */
function register(theme: unknown): { engine: ThemeEngine; skipped: boolean; id: string } {
  const id = (theme as { id: string }).id;
  const model = parseAppModel(
    JSON.stringify({ metadataVersion: '1.0', app: { id: 'a', version: '1' }, themes: [theme] })
  );
  const engine = new ThemeEngine();
  const skipped = engine.registerThemes(model.themes).some((s) => s.id === id);
  return { engine, skipped, id };
}

describe('theme validation cross-language vectors — real client pipeline (#88)', () => {
  const cases = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: ThemeCase[] }).cases;

  it('loads the shared corpus', () => {
    expect(cases.length).toBeGreaterThan(0);
  });

  for (const testCase of cases) {
    it(`registers case "${testCase.name}" per the client contract`, () => {
      const { engine, skipped, id } = register(testCase.theme);
      if (testCase.client.throws === true) {
        // A cycle (color or density) is fail-closed: the theme is skipped, never registered.
        expect(skipped).toBe(true);
        return;
      }
      expect(skipped).toBe(false); // valid OR unresolved-but-tolerated → registered
      // #310: whatever registers, every RESOLVED token obeys the rule (the induction, checked).
      if (testCase.theme.kind === 'density') {
        engine.setDensity(id);
      } else {
        engine.setColorTheme(id);
      }
      for (const [name, value] of Object.entries(engine.tokens())) {
        expect(
          isTokenValue('color', value) || isTokenValue('density', value),
          `${name}=${value}`
        ).toBe(true);
      }
      const resolvesEmpty = testCase.client.resolvesEmpty ?? [];
      if (resolvesEmpty.length > 0) {
        // Select the theme on its own axis so its (tolerated) dangling ref is in the active flattened map.
        if (testCase.theme.kind === 'density') {
          engine.setDensity(id);
        } else {
          engine.setColorTheme(id);
        }
        const tokens = engine.tokens() as Record<string, string>;
        for (const token of resolvesEmpty) {
          expect(tokens[token]).toBe(''); // a dangling ref flattens to '' — tolerated, not skipped
        }
      }
    });
  }
});
