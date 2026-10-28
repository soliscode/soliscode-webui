import { readFileSync } from 'node:fs';
import { join } from 'node:path';

import { CONTRACT, parsePackDeclaration } from '@soliscode/panel-sdk';
import { checkPack } from '@soliscode/panel-sdk/testing';
import { describe, expect, it } from 'vitest';

import pack from './index.js';

const declaration: unknown = JSON.parse(
  readFileSync(join(import.meta.dirname, '..', 'pack.json'), 'utf8')
);

describe('the finance pack module agrees with its declaration', () => {
  const parsed = parsePackDeclaration(declaration);

  it('the declaration parses under the shared rules', () => {
    expect(parsed.errors).toEqual([]);
  });

  it('id, version and contract equal pack.json (the shell refuses a module that disagrees)', () => {
    expect(pack.id).toBe(parsed.declaration?.id);
    expect(pack.version).toBe(parsed.declaration?.version);
    expect(pack.contract).toBe(CONTRACT);
  });

  it('every declared view type has a mount, and nothing else does', () => {
    const names = [...(parsed.declaration?.viewTypes.values() ?? [])].map((vt) => vt.name);
    expect(Object.keys(pack.views).sort()).toEqual(names.sort());
  });
});

describe('the panel pack kit (#276)', () => {
  it('the SHIPPED module (canvas renderer) passes, every case of every type', async () => {
    const report = await checkPack(await import('./index.js'), declaration);
    expect(report.failures).toEqual([]);
    expect(report.ran.map((line) => line.split(':')[0])).toEqual([
      'finance.candlestick / every slot bound',
      'finance.candlestick / only the required slots bound',
      'finance.candlestick / every value absent',
      'finance.order-book / every slot bound',
      'finance.order-book / only the required slots bound',
      'finance.order-book / every value absent',
      // Every depth-chart slot is required, so the kit has no "only the required slots" case for it.
      'finance.depth-chart / every slot bound',
      'finance.depth-chart / every value absent',
    ]);
  });
});
