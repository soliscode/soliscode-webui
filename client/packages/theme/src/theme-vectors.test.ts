import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { DENSITY_NORMAL } from './built-in-themes.js';
import { flattenTokens, mergeTokens } from './resolve.js';
import type { ColorThemeDefinition } from './tokens.js';

// The TS half of the app-theme token-graph cross-language contract (#88): the SAME cases the Java
// MetadataValidator asserts on (ThemesVectorTest) are run through the client resolver. The resolver THROWS
// on a token-reference cycle (the boot crash the server prevents) but TOLERATES an unresolved reference
// (flattening it to ''). That runtime-tolerates / publish-rejects split is the intentional divergence this
// corpus pins — neither side may drift from it.
const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/themes/validation-cases-v1.json'
);

interface RawTheme {
  id: string;
  kind: string;
  mode?: string;
  tokens?: {
    semantic?: Record<string, string>;
    component?: Record<string, string>;
    series?: string[];
    ref?: { seeds?: Record<string, string>; ramps?: Record<string, string>; series?: string[] };
  };
}
interface ThemeCase {
  name: string;
  theme: RawTheme;
  client: { throws?: boolean; resolvesEmpty?: string[]; skip?: boolean };
}

/** Build the ColorThemeDefinition the client resolver would merge (mirrors interpreter.ts interpretThemes). */
function toColorTheme(raw: RawTheme): ColorThemeDefinition {
  const t = raw.tokens ?? {};
  return {
    id: raw.id,
    kind: 'color',
    mode: raw.mode === 'dark' ? 'dark' : 'light',
    provenance: 'app',
    tokens: {
      ...(t.ref
        ? { ref: { seeds: t.ref.seeds ?? {}, ramps: t.ref.ramps, series: t.ref.series } }
        : {}),
      ...(t.semantic ? { semantic: t.semantic } : {}),
      ...(t.component ? { component: t.component } : {}),
      ...(t.series ? { series: t.series } : {}),
    },
  };
}

describe('theme validation cross-language vectors — client resolver (#88)', () => {
  const cases = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: ThemeCase[] }).cases;

  it('loads the shared corpus', () => {
    expect(cases.length).toBeGreaterThan(0);
  });

  for (const c of cases.filter((tc) => tc.client.skip !== true)) {
    it(`resolves case "${c.name}" per the client contract`, () => {
      const run = (): Record<string, string> =>
        flattenTokens(mergeTokens(toColorTheme(c.theme), DENSITY_NORMAL));
      if (c.client.throws === true) {
        expect(run).toThrow(/cycle/); // a cycle is a hard client failure (the boot crash the server blocks)
        return;
      }
      const flat = run(); // no throw — including for an unresolved ref, which the resolver tolerates
      for (const token of c.client.resolvesEmpty ?? []) {
        expect(flat[token]).toBe(''); // a dangling reference flattens to '' (NOT an error, unlike the server)
      }
    });
  }
});
