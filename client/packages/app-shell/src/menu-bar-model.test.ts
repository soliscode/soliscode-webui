/**
 * The bar's top level, and the `menus[]` ↔ `menuLocation` merge (ADR-0029 §5 as gated).
 *
 * The merge is the decision the design gate turned on: two menu-authoring vocabularies that §5b says
 * must stop disagreeing. Everything asserted here is a rule that had to be *stated* rather than derived
 * — deriving it from §5's defaults puts a document's own menu items last.
 */
import { describe, expect, it } from 'vitest';

import type { ScopedAction } from './action-placement.js';
import type { ActionModel, MenuModel } from './interpreter.js';
import { buildMenuBar, type BarEntry } from './menu-bar-model.js';
import { describeMenu } from './menu-model.js';

const action = (
  id: string,
  menuLocation: string,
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
  scope: 'global',
});

const lowered = (id: string): ActionModel => ({
  id,
  label: id,
  target: { kind: 'builtin', action: 'notifications' },
});

const shape = (entries: BarEntry[]): string[] =>
  entries.map((e) =>
    e.kind === 'action' ? `!${e.action.id}` : `${e.title}(${describeMenu(e.nodes).join(',')})`
  );

const MENUS: MenuModel[] = [
  { id: 'menu.main', title: 'Market', items: [{ type: 'builtin', actionId: 'legacy-menu:0' }] },
];

describe('buildMenuBar', () => {
  it('a ONE-segment path renders directly in the bar, as every global action did before 1.9', () => {
    expect(shape(buildMenuBar([], () => undefined, [action('save', 'Save')]))).toEqual(['!save']);
  });

  it('a longer path nests under a menu titled by its first segment', () => {
    expect(shape(buildMenuBar([], () => undefined, [action('open', 'File/Open')]))).toEqual([
      'File(open)',
    ]);
  });

  it('MERGES an authored action into a `menus[]` menu of the same TITLE, lowered items first', () => {
    // By title, not by id: §5 promises no existing `menuLocation` value changes meaning, and matching
    // by id would break that for every document already carrying one.
    //
    // Lowered items first is an EXCEPTION, stated rather than derived — they carry no `menuGroup`, and
    // §5's default sorts ungrouped items last, so deriving it would put the document's own menu items
    // behind the actions that merged in.
    expect(shape(buildMenuBar(MENUS, lowered, [action('watch', 'Market/Watchlist')]))).toEqual([
      'Market(legacy-menu:0,---,watch)',
    ]);
  });

  it('appends a menu that only a `menuLocation` created, after every declared one', () => {
    expect(shape(buildMenuBar(MENUS, lowered, [action('t', 'Tools/Thing')]))).toEqual([
      'Market(legacy-menu:0)',
      'Tools(t)',
    ]);
  });

  it('nests two levels below the bar', () => {
    expect(
      shape(buildMenuBar([], () => undefined, [action('w', 'Market/Open/Watchlist')]))
    ).toEqual(['Market(Open[,w,])']);
  });

  it('orders within a merged menu by group and order, after the lowered items', () => {
    expect(
      shape(
        buildMenuBar(MENUS, lowered, [
          action('b', 'Market/B', { menuGroup: '2_b', menuOrder: 10 }),
          action('a', 'Market/A', { menuGroup: '1_a', menuOrder: 10 }),
        ])
      )
    ).toEqual(['Market(legacy-menu:0,---,a,---,b)']);
  });

  it('keeps a malformed path out of the bar without dropping the action elsewhere', () => {
    expect(shape(buildMenuBar([], () => undefined, [action('bad', '/leading')]))).toEqual([]);
  });

  it("does not let a second menu of the same title absorb the first one's actions", () => {
    const twice: MenuModel[] = [
      { id: 'a', title: 'Market', items: [] },
      { id: 'b', title: 'Market', items: [] },
    ];
    expect(shape(buildMenuBar(twice, () => undefined, [action('x', 'Market/X')]))).toEqual([
      'Market(x)',
      'Market()',
    ]);
  });
});
