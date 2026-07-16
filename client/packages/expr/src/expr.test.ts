import { describe, expect, it } from 'vitest';

import { compile, ExprParseError, ExprRuntimeError, parse } from './index.js';

describe('compile / bool', () => {
  it('compiles once and evaluates against different contexts', () => {
    const guard = compile('selection.count >= min');
    expect(guard.bool({ selection: { count: 3 }, min: 2 })).toBe(true);
    expect(guard.bool({ selection: { count: 1 }, min: 2 })).toBe(false);
    expect(guard.source).toBe('selection.count >= min');
  });

  it('bool() swallows a runtime type error to false (fail-closed guard)', () => {
    const guard = compile('row.qty > 0');
    expect(guard.bool({ row: {} })).toBe(false); // row.qty is undefined → comparison throws → false
    expect(guard.bool({})).toBe(false); // row is undefined → member access throws → false
  });

  it('bool() coerces the grammar truthiness (empty string/list/0 are falsey)', () => {
    expect(compile('""').bool({})).toBe(false);
    expect(compile('[]').bool({})).toBe(false);
    expect(compile('0').bool({})).toBe(false);
    expect(compile('"x"').bool({})).toBe(true);
    expect(compile('[1]').bool({})).toBe(true);
  });

  it('eval() surfaces a runtime error (only bool() swallows it)', () => {
    expect(() => compile('size(5)').eval({})).toThrow(ExprRuntimeError);
  });
});

describe('parse errors (fail-closed at interpret time)', () => {
  it('throws ExprParseError with a character position', () => {
    try {
      parse('1 +');
      expect.unreachable('should have thrown');
    } catch (err) {
      expect(err).toBeInstanceOf(ExprParseError);
      expect((err as ExprParseError).position).toBeGreaterThanOrEqual(0);
    }
  });

  it('rejects an unknown function and a bad has() argument', () => {
    expect(() => parse('frobnicate(1)')).toThrow(ExprParseError);
    expect(() => parse('has("literal")')).toThrow(/member or index/);
  });
});
