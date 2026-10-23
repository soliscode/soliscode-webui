import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import { Ajv2020 } from 'ajv/dist/2020.js';
import { describe, expect, it } from 'vitest';

import { valueSchema } from './values.js';

// The value rules against the SAME fixture Java's SettingValuesVectorTest and the settings package's
// vector test run (#271): a third runner, so the schema's mapping cannot drift from the server's rule.
// A value the server accepts must pass here, always. A value the server rejects must fail here, unless
// it is on the stated looseness: a decimal STRING, which JSON Schema can neither parse as JavaScript
// does nor bound by value (#277, ADR-0045 §S7).

interface ValueCase {
  name: string;
  declaration: Record<string, unknown>;
  value: unknown;
  accept: boolean;
}

const fixture = JSON.parse(
  readFileSync(
    join(
      import.meta.dirname,
      '..',
      '..',
      '..',
      '..',
      'metadata/vectors/setting-values/setting-values.json'
    ),
    'utf8'
  )
) as { cases: ValueCase[] };

const ajv = new Ajv2020({ strictTypes: false });
const accepts = (declaration: unknown, value: unknown): boolean =>
  ajv.validate(valueSchema(declaration), value);

/** The stated looseness: a decimal string the server refuses (non-numeric, non-finite, out of bounds). */
const looseness = (c: ValueCase): boolean =>
  c.declaration['type'] === 'decimal' && typeof c.value === 'string';

describe('value rules against the setting-values vectors (shared with Java and the settings package)', () => {
  it('has the fixture', () => {
    expect(fixture.cases.length).toBeGreaterThan(50);
  });

  for (const c of fixture.cases) {
    it(`${c.name} (server ${c.accept ? 'accepts' : 'rejects'})`, () => {
      if (c.accept) {
        expect(accepts(c.declaration, c.value)).toBe(true); // never stricter
      } else if (!looseness(c)) {
        expect(accepts(c.declaration, c.value)).toBe(false);
      } else {
        expect(accepts(c.declaration, c.value)).toBe(true); // the looseness, exactly where stated
      }
    });
  }

  it('the looseness is used only by decimal strings the server rejects', () => {
    const loose = fixture.cases.filter((c) => !c.accept && accepts(c.declaration, c.value));
    expect(loose.every(looseness)).toBe(true);
    expect(loose.length).toBeGreaterThan(0);
  });
});
