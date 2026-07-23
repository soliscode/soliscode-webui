import { describe, expect, it } from 'vitest';

import { toolbarSlot, type ScopedAction } from './action-placement.js';
import type { ActionModel } from './interpreter.js';

const action = (over: Partial<ActionModel>): ActionModel => ({
  id: over.id ?? 'a',
  label: over.label ?? 'A',
  target: { kind: 'builtin', action: 'settings' },
  ...over,
});

const scoped = (over: Partial<ActionModel>, scope: ScopedAction['scope']): ScopedAction => ({
  action: action(over),
  scope,
});

describe('toolbarSlot (ADR-0019 #70)', () => {
  it('fails closed on an unknown placement (a metadata typo)', () => {
    expect(toolbarSlot(scoped({ placement: 'typo' }, 'panel'), 'panel')).toBe('hidden');
  });

  it('hides actions bound to another surface (menu / context / row-inline / menuLocation)', () => {
    expect(toolbarSlot(scoped({ placement: 'menu' }, 'panel'), 'panel')).toBe('hidden');
    expect(toolbarSlot(scoped({ placement: 'context' }, 'panel'), 'panel')).toBe('hidden');
    expect(toolbarSlot(scoped({ placement: 'row-inline' }, 'panel'), 'panel')).toBe('hidden');
    expect(toolbarSlot(scoped({ menuLocation: 'File/Open' }, 'panel'), 'panel')).toBe('hidden');
  });

  it('splits own-scope actions by primary: primary → inline, the rest → overflow', () => {
    expect(toolbarSlot(scoped({ primary: true }, 'panel'), 'panel')).toBe('inline');
    expect(toolbarSlot(scoped({}, 'panel'), 'panel')).toBe('overflow'); // no primary → overflow (the spec)
  });

  it('lets an explicit placement override the primary split', () => {
    // placement wins even against primary.
    expect(toolbarSlot(scoped({ placement: 'overflow', primary: true }, 'panel'), 'panel')).toBe(
      'overflow'
    );
    expect(toolbarSlot(scoped({ placement: 'toolbar' }, 'panel'), 'panel')).toBe('inline');
  });

  it('keeps an inherited action out unless it opts into a toolbar-surface placement', () => {
    // A broader-scope action with no toolbar opt-in must not leak into the panel header / view toolbar.
    expect(toolbarSlot(scoped({ primary: true }, 'global'), 'panel')).toBe('hidden');
    expect(toolbarSlot(scoped({}, 'view'), 'panel')).toBe('hidden'); // view inherited into a panel? no
    // Opt-in: toolbar → inline, overflow → overflow.
    expect(toolbarSlot(scoped({ placement: 'toolbar' }, 'global'), 'panel')).toBe('inline');
    expect(toolbarSlot(scoped({ placement: 'overflow' }, 'global'), 'panel')).toBe('overflow');
  });

  it('applies the same split to the view toolbar (shared predicate, no drift)', () => {
    expect(toolbarSlot(scoped({ primary: true }, 'view'), 'view')).toBe('inline');
    expect(toolbarSlot(scoped({}, 'view'), 'view')).toBe('overflow');
    expect(toolbarSlot(scoped({ placement: 'overflow' }, 'view'), 'view')).toBe('overflow');
    expect(toolbarSlot(scoped({ placement: 'toolbar' }, 'panel'), 'view')).toBe('inline'); // panel→view opt-in
  });
});
