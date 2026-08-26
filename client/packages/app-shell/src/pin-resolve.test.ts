/**
 * The RENDER half of the pin model (ADR-0029 §6) — and specifically the two properties that separate it
 * from the WRITE half, because conflating them loses a user's pins rather than merely misrendering.
 */
import { describe, expect, it } from 'vitest';

import type { ScopedAction } from './action-placement.js';
import { interpret, type ActionModel } from './interpreter.js';
import { splitByPins, splitToolbar, type ToolbarMember } from './pin-resolve.js';
import { MAX_PINS } from './pin-policy.js';

function action(id: string, scopedId?: string, extra: Partial<ActionModel> = {}): ActionModel {
  return {
    id,
    label: id,
    target: { kind: 'builtin', action: 'settings' },
    pinModel: true,
    ...(scopedId === undefined ? {} : { scopedId }),
    ...extra,
  };
}

const member = (
  a: ActionModel,
  scope: ScopedAction['scope'] = 'view',
  slot: ToolbarMember['slot'] = 'overflow'
): ToolbarMember => ({ scoped: { action: a, scope }, enabled: true, slot });

describe('splitByPins', () => {
  it('promotes pinned members to the inline strip, in PIN order not document order', () => {
    const a = { action: action('a', 'view:p/v#a'), scope: 'view' as const };
    const b = { action: action('b', 'view:p/v#b'), scope: 'view' as const };
    const { inline, overflow } = splitByPins([a, b], ['action:view:p/v#b', 'action:view:p/v#a']);
    expect(inline.map((m) => m.action.id)).toEqual(['b', 'a']);
    expect(overflow).toEqual([]);
  });

  it('SKIPS an entry that does not resolve here, leaving the rest in order', () => {
    // The app-wide `view-toolbar` list names actions in other panels. This surface shows none of them
    // and must simply not render them — the write path is the only thing allowed to remove an entry.
    const mine = { action: action('mine', 'view:p/v#mine'), scope: 'view' as const };
    const { inline } = splitByPins(
      [mine],
      ['action:view:other/v#theirs', 'action:view:p/v#mine', 'action:panel:other#more']
    );
    expect(inline.map((m) => m.action.id)).toEqual(['mine']);
  });

  it('matches by EXACT scope-qualified id — never by bare name', () => {
    // A pin naming the PANEL action must not bind to the nearer view action of the same name, which is
    // a different action with a different target. Binding it would invoke the wrong command.
    const nearer = { action: action('cancel', 'view:p/v#cancel'), scope: 'view' as const };
    const { inline, overflow } = splitByPins([nearer], ['action:panel:p#cancel']);
    expect(inline).toEqual([]);
    expect(overflow.map((m) => m.action.id)).toEqual(['cancel']);
  });

  it('an action with no spellable wire id can never be pinned', () => {
    const unnameable = { action: action('a/b'), scope: 'view' as const };
    expect(splitByPins([unnameable], ['action:view:p/v#a/b']).inline).toEqual([]);
  });

  it('caps what the SURFACE renders, not what the list holds', () => {
    const many = Array.from({ length: MAX_PINS + 5 }, (_, i) =>
      action(`a${String(i)}`, `view:p/v#a${String(i)}`)
    );
    const members = many.map((a) => ({ action: a, scope: 'view' as const }));
    const pins = many.map((a) => `action:${String(a.scopedId)}`);
    const { inline, overflow } = splitByPins(members, pins);
    expect(inline).toHaveLength(MAX_PINS);
    expect(overflow).toHaveLength(5); // the tail is still reachable, not lost
  });
});

describe('splitToolbar', () => {
  it('1.9: every member defaults to the OVERFLOW and only a pin promotes it', () => {
    // The overflow survives this slice deliberately: it is the own-scope default home, and deleting it
    // before slice 3 builds the per-surface menus would strand every action declaring no `toolbars`.
    const plain = member(action('plain', 'view:p/v#plain'));
    const pinned = member(action('pinned', 'view:p/v#pinned'));
    const { inline, overflow } = splitToolbar([plain, pinned], ['action:view:p/v#pinned']);
    expect(inline.map((m) => m.scoped.action.id)).toEqual(['pinned']);
    expect(overflow.map((m) => m.scoped.action.id)).toEqual(['plain']);
  });

  it('=<1.8: the declared `primary` split still applies, with no pin list at all', () => {
    const legacy = (id: string, slot: ToolbarMember['slot']): ToolbarMember => ({
      scoped: { action: action(id, undefined, { pinModel: undefined }), scope: 'view' },
      enabled: true,
      slot,
    });
    const { inline, overflow } = splitToolbar([legacy('p', 'inline'), legacy('q', 'overflow')], []);
    expect(inline.map((m) => m.scoped.action.id)).toEqual(['p']);
    expect(overflow.map((m) => m.scoped.action.id)).toEqual(['q']);
  });

  it('an inherited panel action pinned into a view toolbar renders there', () => {
    // The capability the retired inherited `placement: "toolbar"` had (ADR-0029 §6).
    const inherited = member(action('export', 'panel:p#export'), 'panel');
    const { inline } = splitToolbar([inherited], ['action:panel:p#export']);
    expect(inline.map((m) => m.scoped.action.id)).toEqual(['export']);
  });
});

describe('the interpreter DROPS what 1.9 retired (ADR-0029 §6)', () => {
  const doc = (version: string, action: Record<string, unknown>): string =>
    JSON.stringify({
      metadataVersion: version,
      app: { id: 'a', version: '1' },
      actions: [{ name: 'save', label: 'Save', target: { builtin: 'settings' }, ...action }],
    });
  const saved = (version: string, extra: Record<string, unknown>): ActionModel | undefined =>
    interpret(doc(version, extra)).actions.get('save');

  it('=<1.8 keeps `primary` and the two toolbar placements', () => {
    expect(saved('1.8', { primary: true })?.primary).toBe(true);
    expect(saved('1.8', { placement: 'toolbar' })?.placement).toBe('toolbar');
    expect(saved('1.8', { placement: 'overflow' })?.placement).toBe('overflow');
    expect(saved('1.8', {})?.pinModel).toBeUndefined();
  });

  it('1.9 drops `primary`', () => {
    // The server REJECTS it at 1.9; this is the mirroring client drop. Without it a document that
    // slipped past an older validator would still render from a field 1.9 retired — which is the
    // divergence the shared vectors exist to prevent.
    expect(saved('1.9', { primary: true })?.primary).toBeUndefined();
  });

  it('1.9 drops `placement: "toolbar"` and `placement: "overflow"`, keeping the survivors', () => {
    expect(saved('1.9', { placement: 'toolbar' })?.placement).toBeUndefined();
    expect(saved('1.9', { placement: 'overflow' })?.placement).toBeUndefined();
    expect(saved('1.9', { placement: 'context' })?.placement).toBe('context');
  });

  it('1.9 marks the action as pin-model governed, and parses `toolbars`', () => {
    expect(saved('1.9', {})?.pinModel).toBe(true);
    expect(saved('1.9', { toolbars: { topbar: 'pinned' } })?.toolbars).toEqual({
      topbar: 'pinned',
    });
    // Anything the server rejects is dropped rather than half-kept.
    expect(saved('1.9', { toolbars: { sidebar: 'pinned' } })?.toolbars).toBeUndefined();
    expect(saved('1.9', { toolbars: { topbar: 'maybe' } })?.toolbars).toBeUndefined();
    expect(saved('1.8', { toolbars: { topbar: 'pinned' } })?.toolbars).toBeUndefined();
  });
});
