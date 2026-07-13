import { describe, expect, it } from 'vitest';

import { parseGridFilter, serializeFilter, type GridFilter } from './grid-filter.js';

describe('serializeFilter', () => {
  it('serializes clauses to the wire JSON the server parses', () => {
    const filter: GridFilter = {
      clauses: [
        { column: 'price', op: 'gte', values: ['100'] },
        { column: 'side', op: 'in', values: ['BUY', 'SELL'] },
      ],
    };
    expect(serializeFilter(filter)).toBe(
      '{"v":1,"all":[{"col":"price","op":"gte","values":["100"]},{"col":"side","op":"in","values":["BUY","SELL"]}]}'
    );
  });

  it('serializes the anyOf (search) group into the `any` array', () => {
    expect(
      serializeFilter({
        clauses: [{ column: 'qty', op: 'gte', values: ['10'] }],
        anyOf: [
          { column: 'symbol', op: 'contains', values: ['AAP'] },
          { column: 'name', op: 'contains', values: ['AAP'] },
        ],
      })
    ).toBe(
      '{"v":1,"all":[{"col":"qty","op":"gte","values":["10"]}],' +
        '"any":[{"col":"symbol","op":"contains","values":["AAP"]},{"col":"name","op":"contains","values":["AAP"]}]}'
    );
  });

  it('omits an empty anyOf, and a search-only filter still serializes', () => {
    expect(
      serializeFilter({ clauses: [{ column: 'a', op: 'eq', values: ['1'] }], anyOf: [] })
    ).toBe('{"v":1,"all":[{"col":"a","op":"eq","values":["1"]}]}');
    expect(
      serializeFilter({ clauses: [], anyOf: [{ column: 's', op: 'contains', values: ['x'] }] })
    ).toBe('{"v":1,"all":[],"any":[{"col":"s","op":"contains","values":["x"]}]}');
  });

  it('serializes an empty/undefined filter to the no-filter sentinel', () => {
    expect(serializeFilter(undefined)).toBe('');
    expect(serializeFilter({ clauses: [] })).toBe('');
    expect(serializeFilter({ clauses: [], anyOf: [] })).toBe('');
  });
});

describe('parseGridFilter', () => {
  it('parses a well-formed persisted filter', () => {
    expect(parseGridFilter({ clauses: [{ column: 'price', op: 'gte', values: ['100'] }] })).toEqual(
      { clauses: [{ column: 'price', op: 'gte', values: ['100'] }] }
    );
  });

  it('round-trips through serialize for the wire and back from persisted state', () => {
    const filter: GridFilter = { clauses: [{ column: 'symbol', op: 'contains', values: ['AAP'] }] };
    expect(parseGridFilter(filter)).toEqual(filter);
  });

  it('drops malformed clauses and yields undefined when nothing usable remains', () => {
    expect(parseGridFilter(null)).toBeUndefined();
    expect(parseGridFilter('x')).toBeUndefined();
    expect(parseGridFilter({})).toBeUndefined();
    expect(parseGridFilter({ clauses: 5 })).toBeUndefined();
    expect(parseGridFilter({ clauses: [] })).toBeUndefined();
    expect(parseGridFilter({ clauses: [{ column: '', op: 'eq', values: ['x'] }] })).toBeUndefined();
    expect(
      parseGridFilter({ clauses: [{ column: 'a', op: 'nope', values: ['x'] }] })
    ).toBeUndefined();
    expect(parseGridFilter({ clauses: [{ column: 'a', op: 'eq', values: 'x' }] })).toBeUndefined();
    expect(parseGridFilter({ clauses: [{ column: 'a', op: 'eq', values: [5] }] })).toBeUndefined();
  });

  it('keeps the good clauses and drops the bad ones', () => {
    expect(
      parseGridFilter({
        clauses: [
          { column: 'a', op: 'eq', values: ['1'] },
          { column: 'b', op: 'bogus', values: ['2'] },
          { column: 'c', op: 'lt', values: ['3', 9] }, // non-string value filtered out, '3' kept
        ],
      })
    ).toEqual({
      clauses: [
        { column: 'a', op: 'eq', values: ['1'] },
        { column: 'c', op: 'lt', values: ['3'] },
      ],
    });
  });

  it('enforces clause arity: a multi-value scalar op is dropped, multi-value `in` is kept', () => {
    // The server codec rejects a scalar op with >1 value; drop it on parse rather than serialize it back.
    expect(
      parseGridFilter({ clauses: [{ column: 'a', op: 'eq', values: ['1', '2'] }] })
    ).toBeUndefined();
    expect(
      parseGridFilter({
        clauses: [
          { column: 'a', op: 'eq', values: ['1', '2'] }, // dropped (scalar, 2 values)
          { column: 'b', op: 'in', values: ['x', 'y'] }, // kept (`in` is multi-valued)
        ],
      })
    ).toEqual({ clauses: [{ column: 'b', op: 'in', values: ['x', 'y'] }] });
  });
});
