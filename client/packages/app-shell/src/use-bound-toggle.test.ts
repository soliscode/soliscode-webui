import { compile } from '@soliscode/expr';
import { describe, expect, it } from 'vitest';

import { subjectKeys } from './use-bound-toggle.js';

const keys = (source: string, ctx: Record<string, unknown>): string[] =>
  subjectKeys(compile(source), ctx);

describe('subjectKeys (ADR-0029 §2, slice 1b-2)', () => {
  it('a scalar names one subject', () => {
    expect(keys('row.key', { row: { key: 'o1' } })).toEqual(['o1']);
  });

  it('a list names many — `selection.keys` is the reach the bound form exists for', () => {
    expect(keys('selection.keys', { selection: { keys: ['o1', 'o2'] } })).toEqual(['o1', 'o2']);
  });

  it('coerces the scalar types a row key can actually be', () => {
    // Keys arrive as strings on the wire; a numeric or boolean column resolves to the same identity.
    expect(keys('row.id', { row: { id: 42 } })).toEqual(['42']);
    expect(keys('row.id', { row: { id: true } })).toEqual(['true']);
  });

  it('an unresolvable key names NO subjects — the toggle then reads unknown', () => {
    // Fail closed: a toggle over a subject set it could not compute must not answer as though it had.
    expect(keys('row.missing', { row: {} })).toEqual([]);
    expect(keys("'x' in 7", {})).toEqual([]); // throws at runtime
  });

  it('a list with ANY unusable element resolves to nothing', () => {
    // Dropping the bad ones would silently narrow the question: the toggle would answer about a
    // SUBSET and look determinate doing it — a determinate answer to a question nobody asked. The
    // mutation that dropped them instead survived a suite testing only clean lists.
    expect(keys('selection.keys', { selection: { keys: ['o1', null] } })).toEqual([]);
    expect(keys('selection.keys', { selection: { keys: ['o1', { nested: 1 }] } })).toEqual([]);
    expect(keys('selection.keys', { selection: { keys: [] } })).toEqual([]);
  });

  it('an OBJECT is not a key', () => {
    // It would stringify to `[object Object]` and filter for a row that does not exist — and a
    // subscription that quietly matches nothing looks exactly like a row whose value is false.
    expect(keys('row.nested', { row: { nested: { a: 1 } } })).toEqual([]);
  });
});
