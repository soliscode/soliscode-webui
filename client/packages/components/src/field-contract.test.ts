import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import {
  buildCommandParams,
  compileField,
  type ParamDeclaration,
  type ParamType,
} from './field-contract.js';

interface ParamCase {
  name: string;
  type: ParamType;
  /** Element scalar type for a `list` case (#67). */
  items?: ParamType;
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
        items: testCase.items,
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
    expect(compileField({ id: 'p', type: 'decimal' }).toWire('1.50')).toEqual({
      t: 'decimal',
      v: '1.50',
    });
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

  it('an absent value converts to undefined (omitted), never a fabricated carrier', () => {
    expect(compileField({ id: 'p', type: 'string' }).toWire(undefined)).toBeUndefined();
    expect(compileField({ id: 'q', type: 'int64' }).toWire(null)).toBeUndefined();
  });

  it('trims a decimal so the emitted text is what the server parses', () => {
    expect(compileField({ id: 'p', type: 'decimal' }).validate(' 1.50 ')).toBeUndefined();
    expect(compileField({ id: 'p', type: 'decimal' }).toWire(' 1.50 ')).toEqual({
      t: 'decimal',
      v: '1.50',
    });
  });
});

describe('field contract — list params (#67)', () => {
  it('validates a homogeneous scalar list per element and converts to a list carrier', () => {
    const list = compileField({ id: 'ids', type: 'list', items: 'string' });
    expect(list.validate(['A', 'B'])).toBeUndefined();
    expect(list.validate([])).toBeUndefined(); // an empty list is valid unless required
    expect(list.toWire(['A', 'B'])).toEqual({
      t: 'list',
      v: [
        { t: 'string', v: 'A' },
        { t: 'string', v: 'B' },
      ],
    });
  });

  it('applies the element rules (enum membership / numeric bounds) per item, with the item index', () => {
    const enums = compileField({
      id: 'sides',
      type: 'list',
      items: 'enum',
      values: ['BUY', 'SELL'],
    });
    expect(enums.validate(['BUY', 'HOLD'])).toBe('item 2 must be one of BUY, SELL');
    const ints = compileField({ id: 'qtys', type: 'list', items: 'int64', minimum: 1 });
    expect(ints.validate(['5', '0'])).toBe('item 2 must be >= 1');
    expect(ints.toWire(['5', '10'])).toEqual({
      t: 'list',
      v: [
        { t: 'int64', v: 5n },
        { t: 'int64', v: 10n },
      ],
    });
  });

  it('rejects a non-array, a hole (absent element), and a list with no/nested items', () => {
    const list = compileField({ id: 'ids', type: 'list', items: 'string' });
    expect(list.validate('A')).toBe('must be a list');
    expect(list.validate(['A', null])).toBe('item 2 is required'); // no holes
    expect(compileField({ id: 'x', type: 'list' }).validate(['A'])).toBe('unsupported type'); // no items
    expect(compileField({ id: 'x', type: 'list', items: 'list' }).validate([['A']])).toBe(
      'unsupported type' // no nested lists
    );
  });

  it('a required empty list fails; buildCommandParams surfaces a list element error', () => {
    expect(
      compileField({ id: 'ids', type: 'list', items: 'string', required: true }).validate([])
    ).toBe(
      'is required' // an empty list counts as absent for the required check
    );
    const built = buildCommandParams([{ id: 'ids', type: 'list', items: 'int64' }], {
      ids: ['1', 'x'],
    });
    expect(built.errors).toEqual([{ field: 'ids', message: 'item 2 must be a whole number' }]);
  });
});

describe('field contract — client-only edge cases (the server never receives these)', () => {
  it('rejects an int64 beyond the signed-64 range and refuses to encode it', () => {
    const field = compileField({ id: 'q', type: 'int64' });
    expect(field.validate('9223372036854775808')).toBeDefined(); // Long.MAX + 1
    expect(() => field.toWire('9223372036854775808')).toThrow();
  });

  it('rejects an unsafe-integer number for int64 (precision already lost)', () => {
    expect(
      compileField({ id: 'q', type: 'int64' }).validate(Number.MAX_SAFE_INTEGER + 2)
    ).toBeDefined();
  });

  it('rejects non-finite and fractional timestamps; converts integer millis to micros', () => {
    const field = compileField({ id: 't', type: 'timestamp' });
    expect(field.validate(Number.NaN)).toBeDefined();
    expect(field.validate(Number.POSITIVE_INFINITY)).toBeDefined();
    expect(field.validate(1.9)).toBeDefined();
    expect(field.validate(1_700_000_000_000)).toBeUndefined();
    expect(field.toWire(1_700_000_000_000)).toEqual({ t: 'timestamp', v: 1_700_000_000_000_000n });
  });

  it('rejects a non-finite float64', () => {
    expect(compileField({ id: 'f', type: 'float64' }).validate(Number.NaN)).toBeDefined();
  });
});

describe('buildCommandParams', () => {
  const params: ParamDeclaration[] = [
    { id: 'symbol', type: 'string', required: true },
    { id: 'qty', type: 'int64', required: true },
    { id: 'note', type: 'string' },
  ];

  it('converts a valid values map to wire params, omitting an absent optional param', () => {
    const built = buildCommandParams(params, { symbol: 'AAA', qty: '5' });
    expect(built.errors).toEqual([]);
    expect(built.params).toEqual({
      symbol: { t: 'string', v: 'AAA' },
      qty: { t: 'int64', v: 5n },
    });
  });

  it('collects a validation error for a missing required param (and leaves it out)', () => {
    const built = buildCommandParams(params, { symbol: 'AAA' });
    expect(built.errors).toEqual([{ field: 'qty', message: 'is required' }]);
    expect(built.params['qty']).toBeUndefined();
  });

  it('collects a validation error for a wrong-typed value', () => {
    const built = buildCommandParams(params, { symbol: 'AAA', qty: 'abc' });
    expect(built.errors.map((e) => e.field)).toEqual(['qty']);
    expect(built.params['symbol']).toEqual({ t: 'string', v: 'AAA' });
  });
});
