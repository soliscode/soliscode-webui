import { compile } from '@soliscode/expr';
import { describe, expect, it } from 'vitest';

import { resolveToggleState } from './toggle-state.js';

const at = (src: string, row: Record<string, unknown>) => resolveToggleState(compile(src), { row });

describe('resolveToggleState (ADR-0029 §2)', () => {
  it('reads the row through the expression', () => {
    expect(at("row.status == 'ACTIVE'", { status: 'ACTIVE' })).toBe(true);
    expect(at("row.status == 'ACTIVE'", { status: 'DONE' })).toBe(false);
  });

  it('an expression error is UNKNOWN, not false', () => {
    // The existing guards fail closed to false and that is right for them — hidden/disabled is safe.
    // It is wrong here: a toggle's `false` is a claim about the data, and an expression that threw
    // knows nothing. Rendering unchecked would invite a click based on state never read.
    expect(at("'x' in 7", { status: 'ACTIVE' })).toBeUndefined();
  });

  it('an ABSENT field is unknown, not false', () => {
    // `row.missing` is not "this row is inactive" — it is "this row does not say".
    expect(at('row.missing', { status: 'ACTIVE' })).toBeUndefined();
  });

  it('follows the framework truthiness, so a 1/0 column reads as a state', () => {
    expect(at('row.active', { active: 1 })).toBe(true);
    expect(at('row.active', { active: 0 })).toBe(false);
  });
});
