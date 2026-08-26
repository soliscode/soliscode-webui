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

describe('menuLocation and the pin model (ADR-0029 §6, slice 2)', () => {
  const withMenu = (pinModel: boolean): ScopedAction => ({
    action: {
      id: 'save',
      label: 'Save',
      target: { kind: 'builtin', action: 'settings' },
      menuLocation: 'File/Save',
      ...(pinModel ? { pinModel: true } : {}),
    },
    scope: 'view',
  });

  it('=<1.8: a menuLocation action is still hidden from the toolbar', () => {
    expect(toolbarSlot(withMenu(false), 'view')).toBe('hidden');
  });

  it('1.9: a menuLocation action is NO LONGER hidden — it is a pinnable overflow member', () => {
    // §5 makes `menuLocation` required on every action from 1.9. Keeping the old hide rule would
    // therefore make EVERY action unpinnable the moment slice 3 lands — defensible alone, fatal beside
    // the next slice, which is why this deletion belongs to slice 2 rather than slice 3.
    expect(toolbarSlot(withMenu(true), 'view')).toBe('overflow');
  });

  it('1.9: an INHERITED action is a member only when it names this container in `toolbars`', () => {
    const inherited = (toolbars?: Record<string, 'pinned' | 'available'>): ScopedAction => ({
      action: {
        id: 'export',
        label: 'Export',
        target: { kind: 'builtin', action: 'settings' },
        pinModel: true,
        ...(toolbars === undefined ? {} : { toolbars }),
      },
      scope: 'panel',
    });
    expect(toolbarSlot(inherited(), 'view')).toBe('hidden');
    expect(toolbarSlot(inherited({ 'view-toolbar': 'available' }), 'view')).toBe('overflow');
    // Naming a DIFFERENT container is not an opt-in to this one.
    expect(toolbarSlot(inherited({ 'panel-header': 'pinned' }), 'view')).toBe('hidden');
  });

  it('1.9: an own-scope action with no `toolbars` still has its overflow home', () => {
    const own: ScopedAction = {
      action: {
        id: 'plain',
        label: 'Plain',
        target: { kind: 'builtin', action: 'settings' },
        pinModel: true,
      },
      scope: 'view',
    };
    expect(toolbarSlot(own, 'view')).toBe('overflow');
  });
});
