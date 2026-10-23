import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { bindingProblem } from './bindings.js';
import { parsePackDeclaration } from './declaration.js';

const declare = (slots: Record<string, unknown>) => {
  const vt = parsePackDeclaration({
    id: 'probe',
    version: '1.0.0',
    contract: 1,
    viewTypes: [{ name: 'v', title: 'V', data: { mode: 'rows' }, slots }],
  }).declaration?.viewTypes.get('probe.v');
  if (vt === undefined) {
    throw new Error('invalid test declaration');
  }
  return vt;
};

describe('bindingProblem is safe for author-controlled names (#273 review)', () => {
  it('a bind key named like an Object member is not a slot', () => {
    const vt = declare({ a: { types: ['string'] } });
    expect(bindingProblem(vt, { constructor: 'x' })?.title).toContain(
      "'constructor' is not a slot"
    );
  });

  it('a required slot named like an Object member is unbound when the view does not bind it', () => {
    const vt = declare({ toString: { types: ['string'], required: true } });
    expect(bindingProblem(vt, {})?.title).toContain("'toString' slot");
  });
});

describe('reserved pack ids', () => {
  it("every core consumed setting's namespace is a reserved pack id", () => {
    const file = join(
      dirname(fileURLToPath(import.meta.url)),
      '../../../../metadata/vectors/view-types/consumed-settings.json'
    );
    const consumed = (
      JSON.parse(readFileSync(file, 'utf8')) as { consumedSettings: Record<string, string[]> }
    ).consumedSettings;
    const prefixes = new Set(
      Object.values(consumed)
        .flat()
        .map((id) => id.split('.')[0] ?? '')
    );
    for (const prefix of prefixes) {
      const parsed = parsePackDeclaration({
        id: prefix,
        version: '1.0.0',
        contract: 1,
        viewTypes: [
          { name: 'v', title: 'V', data: { mode: 'rows' }, slots: { a: { types: ['string'] } } },
        ],
      });
      expect(parsed.declaration, prefix).toBeUndefined();
    }
  });
});
