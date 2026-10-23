/**
 * The TS half of the pack-declaration contract (#273, ADR-0045 D3/D6): the SAME
 * `metadata/vectors/packs/declarations.json` the server's `PackDeclarationVectorTest` runs. Accept/reject
 * parity only.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { parsePackDeclaration } from './declaration.js';

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/packs/declarations.json'
);

interface DeclarationCase {
  name: string;
  declaration: unknown;
  valid: boolean;
}

const cases = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: DeclarationCase[] }).cases;

describe('pack declaration vectors (shared with Java)', () => {
  it('has cases', () => {
    expect(cases.length).toBeGreaterThan(40);
  });

  for (const c of cases) {
    it(c.name, () => {
      const parsed = parsePackDeclaration(c.declaration);
      if (c.valid) {
        expect(parsed.errors).toEqual([]);
        expect(parsed.declaration).toBeDefined();
      } else {
        expect(parsed.errors.length).toBeGreaterThan(0);
        expect(parsed.declaration).toBeUndefined();
      }
    });
  }

  it('keys view types by qualified type and fills series defaults', () => {
    const first = cases[0];
    if (first === undefined) {
      throw new Error('no cases');
    }
    const decl = parsePackDeclaration(first.declaration).declaration;
    const bars = decl?.viewTypes.get('probe.bars');
    expect(bars?.data).toEqual({
      mode: 'series',
      x: 'time',
      seriesKey: 'series',
      upsert: 'byX',
      downsample: 'none',
    });
    expect(bars?.slots['time']?.required).toBe(true);
  });
});
