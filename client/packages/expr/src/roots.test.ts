import { describe, expect, it } from 'vitest';

import { compile } from './evaluate.js';
import { referencesRoot } from './roots.js';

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
