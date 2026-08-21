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
    //
    // What this does NOT cover, stated so nobody mistakes it for a proof: it matches the literal
    // text `new SettingsService(`, so a service built by a factory, a helper, or an aliased import
    // is invisible to it. It is a cheap check on the common shape, not the guarantee. The guarantee
    // is that `SettingsService` FAILS CLOSED — an unwired service rejects soundRef values and warns
    // — so a missed root is a loud, self-announcing bug rather than a silent hole.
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
