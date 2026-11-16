/**
 * The declared core view types (ADR-0052 D2/D4, #278): this package's copy is the shared fixture, every
 * type parses and has a mount, and `withCorePanels` answers them without touching the pack registry.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import {
  CORE_VIEW_TYPES,
  coreViewTypeSince,
  coreViewTypes,
  withCorePanels,
} from './core-view-types.js';
import { createPackRegistry } from './packs.js';

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/view-types/core-view-types.json'
);

describe('declared core view types', () => {
  it("this package's copy is the shared fixture, deep-equal", () => {
    const fixture = JSON.parse(readFileSync(FIXTURE, 'utf8')) as { viewTypes: unknown[] };
    expect(CORE_VIEW_TYPES).toEqual(fixture.viewTypes);
  });

  it('parses each, keyed by its bare name, with its since', () => {
    expect(coreViewTypes().map((t) => [t.declaration.type, t.since])).toEqual([['kpi', '1.32']]);
    expect(coreViewTypeSince('kpi')).toBe(32);
    expect(coreViewTypeSince('table')).toBeUndefined();
    expect(coreViewTypeSince('probe.kpi')).toBeUndefined();
  });

  it('withCorePanels answers a declared core type and delegates every other', async () => {
    const packs = createPackRegistry();
    const wrapped = withCorePanels(packs);
    expect(wrapped.viewType('kpi')?.title).toBe('KPI');
    expect(wrapped.problem('kpi')).toBeUndefined();
    expect(wrapped.consumedSettings('kpi')).toEqual([]);
    const loaded = await wrapped.load('kpi');
    expect('contract' in loaded && loaded.contract).toBe(1);
    // Nothing was registered into the pack registry (ADR-0045 D1's rule stands).
    expect(packs.viewType('kpi')).toBeUndefined();
    expect(wrapped.viewType('probe.list')).toBeUndefined();
    expect(wrapped.indexState()).toEqual({ state: 'pending' });
    expect(await wrapped.load('probe.list')).toHaveProperty('problem');
  });
});
