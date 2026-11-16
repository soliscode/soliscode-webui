/**
 * The TS half of the declared-core-type parse (ADR-0052 D1, #278): the SAME
 * `metadata/vectors/view-types/core-view-type-cases.json` Java's `DeclaredCoreTypesTest.parseVectors` runs, plus the
 * shipped declarations in `core-view-types.json`, which must all parse and whose names must be reserved.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { DECLARED_CORE_NAMES, parseCoreViewType, parsePackDeclaration } from './declaration.js';

const VECTORS = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/view-types'
);
const read = (file: string): unknown => JSON.parse(readFileSync(join(VECTORS, file), 'utf8'));

interface Case {
  name: string;
  entry: unknown;
  valid: boolean;
}

const cases = (read('core-view-type-cases.json') as { cases: Case[] }).cases;
const shipped = (read('core-view-types.json') as { viewTypes: unknown[] }).viewTypes;

describe('declared core view type vectors (shared with Java)', () => {
  it('has cases', () => {
    expect(cases.length).toBeGreaterThan(10);
  });

  for (const c of cases) {
    it(c.name, () => {
      const parsed = parseCoreViewType(c.entry);
      if (c.valid) {
        expect(parsed.errors).toEqual([]);
        expect(parsed.viewType).toBeDefined();
      } else {
        expect(parsed.errors.length).toBeGreaterThan(0);
        expect(parsed.viewType).toBeUndefined();
      }
    });
  }

  it('keys a declared core type by its bare name', () => {
    const parsed = parseCoreViewType(cases[0]?.entry);
    expect(parsed.viewType?.declaration.type).toBe('tile');
    expect(parsed.viewType?.since).toBe('1.32');
  });

  it('parses every shipped declaration, and reserves exactly their names', () => {
    const names = shipped.map((entry) => {
      const parsed = parseCoreViewType(entry);
      expect(parsed.errors).toEqual([]);
      return parsed.viewType?.declaration.type;
    });
    expect(names).toEqual([...DECLARED_CORE_NAMES]);
    for (const name of DECLARED_CORE_NAMES) {
      const pack = parsePackDeclaration({
        id: name,
        version: '1.0.0',
        contract: 1,
        viewTypes: [{ name: 'v', title: 'V', data: { mode: 'rows' }, slots: {} }],
      });
      expect(pack.errors.map((e) => e.path)).toContain('/id');
    }
  });
});
