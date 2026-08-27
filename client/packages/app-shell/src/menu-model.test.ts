/**
 * The resolved-menu ordering rule (ADR-0029 §5). `describeMenu`'s flat form is what these assert and
 * what the cross-language corpus asserts, because the rule is invisible to every expectation the
 * corpus could express before: `atScope` returns document order and neither `menuGroup` nor
 * `menuOrder` touches it, so a fixture written against that shape passes whether the rule exists, is
 * inverted, or is deleted.
 */
import { describe, expect, it } from 'vitest';

import type { ScopedAction } from './action-placement.js';
import type { ActionModel } from './interpreter.js';
import { buildMenu, describeMenu, splitMenuPath } from './menu-model.js';

const at = (
  id: string,
  menuLocation: string,
  scope: ScopedAction['scope'] = 'view',
  extra: Partial<ActionModel> = {}
): ScopedAction => ({
  action: {
    id,
    label: id,
    target: { kind: 'builtin', action: 'settings' },
    pinModel: true,
    menuLocation,
    ...extra,
  },
  scope,
});

const menu = (members: ScopedAction[]): string[] => describeMenu(buildMenu(members));

describe('splitMenuPath — the mirror of the server grammar', () => {
  it('accepts a path of up to four non-blank segments', () => {
    expect(splitMenuPath('Order')).toEqual(['Order']);
    expect(splitMenuPath('a/b/c/d')).toEqual(['a', 'b', 'c', 'd']);
  });

  it('rejects what the server rejects', () => {
    expect(splitMenuPath('')).toBeNull();
    expect(splitMenuPath('/Order')).toBeNull();
    expect(splitMenuPath('Order/')).toBeNull();
    expect(splitMenuPath('Order//Cancel')).toBeNull();
    expect(splitMenuPath('Order/   /Cancel')).toBeNull(); // the shared blank rule
    expect(splitMenuPath('a/b/c/d/e')).toBeNull();
  });
});

describe('buildMenu', () => {
  it('nests a multi-segment path under a submenu named by its segment', () => {
    expect(menu([at('cancel', 'Order/Cancel'), at('amend', 'Order/Amend')])).toEqual([
      'Order[',
      'cancel',
      'amend',
      ']',
    ]);
  });

  it('sorts by menuGroup, then menuOrder, and puts a separator between groups', () => {
    expect(
      menu([
        at('b', 'B', 'view', { menuGroup: '2_second', menuOrder: 10 }),
        at('a', 'A', 'view', { menuGroup: '1_first', menuOrder: 20 }),
        at('c', 'C', 'view', { menuGroup: '1_first', menuOrder: 10 }),
      ])
    ).toEqual(['c', 'a', '---', 'b']);
  });

  it('sorts an UNGROUPED item after every grouped one, whichever order they are declared in', () => {
    // BOTH input orders, deliberately. A comparator is called with whichever argument order the
    // engine's sort picks, so asserting one order exercises one branch of the undefined-handling and
    // leaves the other uncovered — a mutation of it survived until this second case existed.
    const plain = at('plain', 'P');
    const grouped = at('grouped', 'G', 'view', { menuGroup: '9_last', menuOrder: 1 });
    expect(menu([plain, grouped])).toEqual(['grouped', '---', 'plain']);
    expect(menu([grouped, plain])).toEqual(['grouped', '---', 'plain']);
  });

  it('sorts an item with no menuOrder after one that has it, in either declared order', () => {
    const none = at('none', 'A', 'view', { menuGroup: '1_g' });
    const ten = at('ten', 'B', 'view', { menuGroup: '1_g', menuOrder: 10 });
    expect(menu([none, ten])).toEqual(['ten', 'none']);
    expect(menu([ten, none])).toEqual(['ten', 'none']);
  });

  it('breaks a group+order tie by NEAREST SCOPE, then declaration order', () => {
    // The clause §5 pins with a fixture rather than leaving to the sort: two documents differing only
    // in declaration order must not render differently.
    const tie = { menuGroup: '1_g', menuOrder: 10 };
    expect(
      menu([
        at('fromGlobal', 'A', 'global', tie),
        at('fromPanel', 'B', 'panel', tie),
        at('fromView', 'C', 'view', tie),
      ])
    ).toEqual(['fromView', 'fromPanel', 'fromGlobal']);
  });

  it('falls back to declaration order only when scope ties too', () => {
    const tie = { menuGroup: '1_g', menuOrder: 10 };
    expect(menu([at('first', 'A', 'view', tie), at('second', 'B', 'view', tie)])).toEqual([
      'first',
      'second',
    ]);
    // …and reversing the document reverses the render, which is what "declaration order" means.
    expect(menu([at('second', 'B', 'view', tie), at('first', 'A', 'view', tie)])).toEqual([
      'second',
      'first',
    ]);
  });

  it('places a submenu at its FIRST-SORTING member, so the actions inside order the node too', () => {
    expect(
      menu([
        at('late', 'Z', 'view', { menuGroup: '9_z', menuOrder: 1 }),
        at('early', 'Sub/Early', 'view', { menuGroup: '1_a', menuOrder: 1 }),
      ])
    ).toEqual(['Sub[', 'early', ']', '---', 'late']);
  });

  it('keeps an action with no or malformed `menuLocation` out of the menu, without dropping it', () => {
    // Publish is the enforcement point for the required field. Dropping the ACTION here would also
    // remove it from its toolbar and from any pin list naming it (ADR-0029 §5 as gated).
    const members = [
      at('ok', 'Fine'),
      { ...at('nopath', 'x'), action: { ...at('nopath', 'x').action, menuLocation: undefined } },
      at('bad', '/leading'),
    ];
    expect(menu(members)).toEqual(['ok']);
  });

  it('renders two actions with the identical full path as two items', () => {
    expect(menu([at('a', 'Same'), at('b', 'Same')])).toEqual(['a', 'b']);
  });
});
