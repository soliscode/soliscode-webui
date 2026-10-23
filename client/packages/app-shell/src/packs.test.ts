import { readFileSync, readdirSync } from 'node:fs';
import { join } from 'node:path';

import { parsePackDeclaration } from '@soliscode/panel-sdk';
import { describe, expect, it } from 'vitest';

import { FIRST_PARTY_PACKS, firstPartyPacks } from './packs.js';

/** The checked-in first-party packs: the one source both the shell and the server read (ADR-0045 D1). */
const PACKS_DIR = join(import.meta.dirname, '..', '..', '..', 'packs');

const idAndVersion = (raw: unknown): string => {
  const parsed = parsePackDeclaration(raw);
  if (parsed.declaration === undefined) {
    throw new Error(`invalid declaration: ${JSON.stringify(parsed.errors)}`);
  }
  return `${parsed.declaration.id}@${parsed.declaration.version}`;
};

describe('first-party packs', () => {
  it('the shell compiles in exactly the checked-in packs, at their declared versions', () => {
    // The server's catalog is pinned to the same directory (ViewTypeConfigurationTest). A pack the
    // server knew and the shell did not would publish clean and render "No installed panel pack".
    const checkedIn = readdirSync(PACKS_DIR, { withFileTypes: true })
      .filter((d) => d.isDirectory())
      .map((d) =>
        idAndVersion(JSON.parse(readFileSync(join(PACKS_DIR, d.name, 'pack.json'), 'utf8')))
      );
    expect(checkedIn.length).toBeGreaterThan(0);
    expect(FIRST_PARTY_PACKS.map((p) => idAndVersion(p.declaration)).sort()).toEqual(
      checkedIn.sort()
    );
  });

  it('finance.candlestick loads its mount from the pack module', async () => {
    expect(firstPartyPacks.viewType('finance.candlestick')?.data.mode).toBe('series');
    const loaded = await firstPartyPacks.load('finance.candlestick');
    expect('mount' in loaded).toBe(true);
  });

  it('the pack settings register with the settings service', () => {
    expect(firstPartyPacks.settingDeclarations().map((d) => d.id)).toEqual([
      'finance.candlestick.upColor',
      'finance.candlestick.downColor',
    ]);
    expect(firstPartyPacks.consumedSettings('finance.candlestick')).toEqual([
      'finance.candlestick.upColor',
      'finance.candlestick.downColor',
    ]);
  });
});
