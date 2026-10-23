/**
 * The cross-language setting-value drift fixture (#271, ADR-0045 D6/D7). The SAME
 * `metadata/vectors/setting-values/setting-values.json` that Java's `SettingValuesVectorTest` runs is
 * read here, so the server's publish check of a `settings[]` default and the client's value rule cannot
 * drift into two rules. The contract is accept/reject parity only.
 *
 * The declaration in each case is a raw JSON object, as metadata supplies it. It is narrowed exactly
 * the way the interpreter narrows one (`values` only when an array, bounds only when finite numbers), so
 * a case like a string `minimum` exercises the same path a published document does.
 */
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { valueMatchesDeclaration } from './settings-service.js';
import type { SettingType } from './types.js';

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/setting-values/setting-values.json'
);

interface ValueCase {
  name: string;
  declaration: Record<string, unknown>;
  value: unknown;
  accept: boolean;
}

const fixture = JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: ValueCase[] };

function finite(v: unknown): number | undefined {
  return typeof v === 'number' && Number.isFinite(v) ? v : undefined;
}

describe('setting-value vectors (shared with Java)', () => {
  it('has cases', () => {
    expect(fixture.cases.length).toBeGreaterThan(50);
  });

  for (const c of fixture.cases) {
    it(c.name, () => {
      const d = c.declaration;
      const decl = {
        type: d['type'] as SettingType,
        values: Array.isArray(d['values']) ? (d['values'] as unknown[]) : undefined,
        minimum: finite(d['minimum']),
        maximum: finite(d['maximum']),
      };
      expect(valueMatchesDeclaration(decl, c.value)).toBe(c.accept);
    });
  }
});
