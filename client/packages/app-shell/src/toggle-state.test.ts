import { compile } from '@soliscode/expr';
import { describe, expect, it } from 'vitest';

import type { ActionModel } from './interpreter.js';
import { resolveToggleState } from './toggle-state.js';

const toggle = (src = "row.status == 'ACTIVE'"): ActionModel =>
  ({
    id: 't',
    label: 'Active',
    control: 'toggle',
    icons: { on: 'check', off: 'close' },
    state: { kind: 'when', when: compile(src) },
    target: { kind: 'builtin', action: 'settings' },
  }) as ActionModel;

const rowCtx = (status: string) => ({ row: { status } });
const selectionCtx = (...statuses: string[]) => ({
  selection: {
    count: statuses.length,
    keys: statuses.map((_, i) => String(i)),
    rows: statuses.map((status) => ({ status })),
  },
});

describe('resolveToggleState (ADR-0029 §2)', () => {
  it('reads a single row through the expression', () => {
    expect(resolveToggleState(toggle(), rowCtx('ACTIVE'))).toEqual({ value: true, mixed: false });
    expect(resolveToggleState(toggle(), rowCtx('DONE'))).toEqual({ value: false, mixed: false });
  });

  it('agrees across a selection whose rows agree', () => {
    expect(resolveToggleState(toggle(), selectionCtx('ACTIVE', 'ACTIVE'))).toEqual({
      value: true,
      mixed: false,
    });
  });

  it('reports MIXED when the selection disagrees, and claims no value', () => {
    // Determinate-only: no tri-state rendering, no "turn all on" convention. A click must never mean
    // something the control did not show, so the surface disables instead.
    expect(resolveToggleState(toggle(), selectionCtx('ACTIVE', 'DONE'))).toEqual({
      value: undefined,
      mixed: true,
    });
  });

  it('an expression error is UNKNOWN, not false', () => {
    // The existing guards fail closed to false and that is right for them — hidden/disabled is safe.
    // It is wrong here: a toggle's `false` is a claim about the data, and an expression that threw
    // knows nothing. Rendering unchecked would invite a click based on state never read.
    const broken = toggle("'x' in 7"); // `in` over a non-collection throws ExprRuntimeError
    expect(resolveToggleState(broken, rowCtx('ACTIVE'))).toEqual({
      value: undefined,
      mixed: false,
    });
  });

  it('an ABSENT field is unknown, not false', () => {
    // `row.missing` is not "this row is inactive" — it is "this row does not say". Rendering
    // unchecked would be the control asserting something it never read.
    expect(resolveToggleState(toggle('row.missing'), rowCtx('ACTIVE'))).toEqual({
      value: undefined,
      mixed: false,
    });
  });

  it('follows the framework truthiness, so a 1/0 column reads as a state', () => {
    expect(resolveToggleState(toggle('row.status'), rowCtx('ACTIVE')).value).toBe(true);
  });

  it('one unreadable row makes the whole selection unknown, never a partial verdict', () => {
    const ctx = {
      selection: { count: 2, keys: ['0', '1'], rows: [{ status: 'ACTIVE' }, {}] },
    };
    expect(resolveToggleState(toggle('row.status'), ctx).value).toBeUndefined();
  });

  it('a view toggle with NO selection reports unknown rather than inventing a state', () => {
    // Disabling it is the guard's job (`selection.min`), not this function's job to guess.
    expect(resolveToggleState(toggle(), { selection: { count: 0, keys: [], rows: [] } })).toEqual({
      value: undefined,
      mixed: false,
    });
  });

  it('returns unknown for a settings-backed toggle or a button — it reads only `state.when`', () => {
    const settingsToggle = {
      ...toggle(),
      state: undefined,
      target: { kind: 'setting', setting: 'x', scope: 'panel' },
    } as unknown as ActionModel;
    expect(resolveToggleState(settingsToggle, rowCtx('ACTIVE')).value).toBeUndefined();
  });
});
