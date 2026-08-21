/**
 * Both composition roots wire the `soundRef` value rule (ADR-0026 §6, #143).
 *
 * This test is the price of choosing injection over a package edge. The design gate's objection was
 * that a rule which is *configuration* can be forgotten — and that there are TWO settings
 * composition roots in production, not one, so "the root wires it" is a claim about two places.
 * `SettingsService` fails closed when unwired, which makes forgetting loud rather than silent; this
 * makes it loud at BUILD time rather than when a user first types into a sound field.
 *
 * It asserts on source text on purpose. The alternative — booting each shell and probing the service
 * — needs a connection, a store and a rendered tree per root, which is a great deal of machinery to
 * establish one fact that is visible directly.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

const SRC = dirname(fileURLToPath(import.meta.url));
/** The whole client tree — the search must not stop at this package (see the sweep below). */
const CLIENT = join(SRC, '../../..');

/** Every file that constructs a SettingsService for production use, relative to `client/`. */
const ROOTS = [
  'packages/app-shell/src/app-shell.tsx',
  'packages/app-shell/src/dialog-window-shell.tsx',
];

describe('settings composition roots', () => {
  it.each(ROOTS)('%s wires the soundRef validator', (file: string) => {
    const src = readFileSync(join(CLIENT, file), 'utf8');
    expect(src).toContain('new SettingsService(');
    expect(src, `${file} constructs a SettingsService without valueValidators`).toContain(
      'valueValidators'
    );
    expect(src, `${file} does not use the shared isSafeAssetRef rule`).toContain('isSafeAssetRef');
  });

  it('no OTHER production file constructs a SettingsService unwired', async () => {
    // The list above is only as good as its completeness, so derive the real one: any non-test
    // source that constructs a service must be a known root. A new shell added without wiring —
    // the exact regression this guards — fails here rather than in a user's sound field.
    //
    // Swept across the WHOLE client tree, not just this package: a first draft searched only
    // app-shell/src, which happens to hold both roots today and would have missed a third added in
    // `apps/` — precisely the case the sweep exists for.
    const { glob } = await import('node:fs/promises').then((fs) => ({
      glob: (fs as unknown as { glob: (p: string, o: object) => AsyncIterable<string> }).glob,
    }));
    const found: string[] = [];
    for await (const entry of glob('{packages,apps}/*/src/**/*.{ts,tsx}', { cwd: CLIENT })) {
      if (entry.includes('.test.') || entry.includes('/dist/')) {
        continue;
      }
      if (readFileSync(join(CLIENT, entry), 'utf8').includes('new SettingsService(')) {
        found.push(entry);
      }
    }
    expect(found.sort()).toEqual([...ROOTS].sort());
  });
});

describe('settings widget render sites', () => {
  // The companion to the composition-root sweep, and it exists because the same mistake happened
  // twice: `renderWidget`'s `validate` is optional, and a call site that omits it silently falls
  // back to "everything is acceptable" — no type error, no test failure, just a control that stops
  // enforcing. A first pass wired SettingsForm and missed BOTH SettingsDialog (the actual global
  // settings surface) and topbar-pins. An optional argument that must always be passed needs a
  // check that it always is.
  it('every production renderWidget call passes a validate argument', async () => {
    const { glob } = await import('node:fs/promises').then((fs) => ({
      glob: (fs as unknown as { glob: (p: string, o: object) => AsyncIterable<string> }).glob,
    }));
    const missing: string[] = [];
    for await (const entry of glob('{packages,apps}/*/src/**/*.{ts,tsx}', { cwd: CLIENT })) {
      if (entry.includes('.test.') || entry.includes('/dist/')) {
        continue;
      }
      const src = readFileSync(join(CLIENT, entry), 'utf8');
      if (!src.includes('renderWidget(') || src.includes('export function renderWidget')) {
        continue;
      }
      // Each call spans lines; take the text from the call to its closing `)}` in JSX and require
      // the rule to appear in it.
      for (const call of src.split('renderWidget(').slice(1)) {
        const body = call.slice(0, call.indexOf(')}'));
        if (!body.includes('validates(')) {
          missing.push(entry);
        }
      }
    }
    expect(missing).toEqual([]);
  });
});
