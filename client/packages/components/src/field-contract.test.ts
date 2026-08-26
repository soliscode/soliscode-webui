import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import type { CommandValue } from '@soliscode/connection';

import {
  buildCommandParams,
  compileField,
  fromCommandValue,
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

describe('fromCommandValue — the inverse of toWire (ADR-0029 §9)', () => {
  it('keeps an int64 EXACT rather than prettifying it into a rounded number', () => {
    // 2^53 + 1: the first integer a double cannot hold. Narrowing it to prefill an order id more
    // prettily is the one outcome worth ruling out — the form would submit a different id than the
    // server sent, and every value in between looks fine.
    expect(fromCommandValue({ t: 'int64', v: 9007199254740993n })).toBe('9007199254740993');
    // ...and a value that IS exact comes back as a number, which is what a numeric control wants.
    expect(fromCommandValue({ t: 'int64', v: 100n })).toBe(100);
  });

  it('round-trips through toWire for every carrier a control can show', () => {
    // The pair is the point: a second converter written at the prefill site would be a second set of
    // carrier arms to keep in step, which this repo has already paid for once.
    const cases: { decl: ParamDeclaration; wire: CommandValue }[] = [
      { decl: { id: 'a', type: 'string' }, wire: { t: 'string', v: 'x' } },
      { decl: { id: 'b', type: 'int64' }, wire: { t: 'int64', v: 42n } },
      { decl: { id: 'c', type: 'float64' }, wire: { t: 'float64', v: 1.5 } },
      { decl: { id: 'd', type: 'decimal' }, wire: { t: 'decimal', v: '1.25' } },
      { decl: { id: 'e', type: 'bool' }, wire: { t: 'bool', v: true } },
      { decl: { id: 'f', type: 'enum', values: ['A'] }, wire: { t: 'enum', v: 'A' } },
    ];
    for (const { decl, wire } of cases) {
      expect(compileField(decl).toWire(fromCommandValue(wire))).toEqual(wire);
    }
  });

  it("converts a timestamp from wire MICROS to the form's MILLIS", () => {
    // The asymmetric carrier: `toWire` multiplies by 1000, so this must divide. Treating it like the
    // `int64` it shares a representation with prefills a date a thousand times too far in the future
    // — and then submits it, because the form believes what it was given.
    const micros = 1_700_000_000_000_000n; // 2023-11-14T22:13:20Z in micros
    expect(fromCommandValue({ t: 'timestamp', v: micros })).toBe(1_700_000_000_000);
    // ...and it round-trips through the pair.
    expect(
      compileField({ id: 't', type: 'timestamp' }).toWire(
        fromCommandValue({ t: 'timestamp', v: micros })
      )
    ).toEqual({ t: 'timestamp', v: micros });
  });

  it('recurses a list instead of flattening it', () => {
    expect(
      fromCommandValue({
        t: 'list',
        v: [
          { t: 'string', v: 'A' },
          { t: 'string', v: 'B' },
        ],
      })
    ).toEqual(['A', 'B']);
  });

  it('prefills nothing for bytes — no control could show it', () => {
    expect(fromCommandValue({ t: 'bytes', v: new Uint8Array([1, 2]) })).toBeUndefined();
  });
});
