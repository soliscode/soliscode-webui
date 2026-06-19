import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import { compileField, type ParamDeclaration, type ParamType } from './field-contract.js';

interface ParamCase {
  name: string;
  type: ParamType;
  required?: boolean;
  values?: string[];
  minimum?: number | string;
  maximum?: number | string;
  value?: unknown;
  valid: boolean;
}

const FIXTURE = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../protocol/swp/vectors/forms/param-cases-v1.json'
);
const cases = (JSON.parse(readFileSync(FIXTURE, 'utf8')) as { cases: ParamCase[] }).cases;

describe('field contract — shared drift fixture (also run by the server validator)', () => {
  for (const testCase of cases) {
    it(testCase.name, () => {
      const declaration: ParamDeclaration = {
        id: 'p',
        type: testCase.type,
        required: testCase.required,
        values: testCase.values,
        minimum: testCase.minimum,
        maximum: testCase.maximum,
      };
      const value = 'value' in testCase ? testCase.value : undefined;
      const error = compileField(declaration).validate(value);
      expect(error === undefined).toBe(testCase.valid);
    });
  }
});

describe('field contract — toWire is exact', () => {
  it('int64 form string beyond 2^53 → exact bigint carrier', () => {
    expect(compileField({ id: 'q', type: 'int64' }).toWire('9007199254740993')).toEqual({
      t: 'int64',
      v: 9007199254740993n,
    });
  });

  it('decimal stays a string (never IEEE float)', () => {
    expect(compileField({ id: 'p', type: 'decimal' }).toWire('1.50')).toEqual({ t: 'decimal', v: '1.50' });
  });

  it('timestamp millis → micros bigint', () => {
    expect(compileField({ id: 't', type: 'timestamp' }).toWire(1_700_000_000_000)).toEqual({
      t: 'timestamp',
      v: 1_700_000_000_000_000n,
    });
  });

  it('enum carries as an enum value', () => {
    expect(compileField({ id: 's', type: 'enum', values: ['BUY'] }).toWire('BUY')).toEqual({
      t: 'enum',
      v: 'BUY',
    });
  });
});
