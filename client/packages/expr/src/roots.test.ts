import { describe, expect, it } from 'vitest';

import { compile } from './evaluate.js';
import { memberPathsOf, referencesRoot } from './roots.js';

describe('referencesRoot — free-identifier analysis (#67 slice 3)', () => {
  const dependsOnRow = (source: string): boolean => referencesRoot(compile(source), 'row');

  it('detects a row reference at the base of a member/index chain', () => {
    expect(dependsOnRow('row')).toBe(true);
    expect(dependsOnRow('row.key')).toBe(true);
    expect(dependsOnRow('row.fields.symbol')).toBe(true);
    expect(dependsOnRow('row.qty * 2 > 100')).toBe(true);
    expect(dependsOnRow('size(row.tags)')).toBe(true);
    expect(dependsOnRow('[row.key, row.symbol]')).toBe(true);
    expect(dependsOnRow('row.key in selection.keys')).toBe(true);
  });

  it('does not treat a whole-array/selection expression as row-dependent', () => {
    expect(dependsOnRow('selection.keys')).toBe(false);
    expect(dependsOnRow('selection.count > 0')).toBe(false);
    expect(dependsOnRow("'literal'")).toBe(false);
    expect(dependsOnRow('42')).toBe(false);
  });

  it('does not match `row` when it appears only as a member property, not an identifier', () => {
    // `foo.row` reads property "row" of `foo` — a string, not a reference to the `row` variable.
    expect(dependsOnRow('foo.row')).toBe(false);
    expect(referencesRoot(compile('foo.row'), 'foo')).toBe(true); // the base identifier still counts
  });
});

describe('memberPathsOf', () => {
  const paths = (src: string) => memberPathsOf(compile(src), 'row');

  it('collects the properties read directly off the root', () => {
    expect([...(paths("row.status == 'OPEN' && row.qty > 0") ?? [])].sort()).toEqual([
      'qty',
      'status',
    ]);
  });

  it('reads nothing from an expression that never mentions the root', () => {
    expect([...(paths('selection.count > 0') ?? [])]).toEqual([]);
  });

  it('is UNKNOWN for a computed index — the property is only known at runtime', () => {
    // The fail direction matters: callers memoize on this, so a wrong narrow answer would skip a
    // re-evaluation that was needed. Unknown means "re-evaluate always".
    expect(paths('row[selection.keys[0]] == 1')).toBeUndefined();
  });

  it('is UNKNOWN when the root is used as a whole value', () => {
    // `has(row)` cannot be written at all — the grammar requires a member/index argument — so
    // `size(row)` is the reachable form of this case.
    expect(paths('size(row) > 0')).toBeUndefined();
  });

  it('sees through nesting, calls and lists', () => {
    expect([...(paths('size([row.a, row.b]) > 0 && !(row.c)') ?? [])].sort()).toEqual([
      'a',
      'b',
      'c',
    ]);
  });

  it('does not confuse a property NAMED like the root', () => {
    // `foo.row` contributes nothing: properties are strings, not identifiers (as `referencesRoot` notes).
    expect([...(paths('foo.row == 1') ?? [])]).toEqual([]);
  });
});
