import { describe, expect, it } from 'vitest';

import { parseRegistryPayload, WindowMirror, type WindowFragment } from './window-registry.js';

function fragment(overrides: Partial<WindowFragment> = {}): WindowFragment {
  return {
    savedKey: 'w-a',
    windowEpoch: 1,
    seq: 1,
    panelIds: ['panel.x'],
    layout: { grid: {}, panels: {} },
    viewState: {},
    panelFramework: {},
    ...overrides,
  };
}

describe('window registry (layout-manager.md §Multi-window v2; #34)', () => {
  it('keeps the latest fragment per key, fenced by (windowEpoch, seq)', () => {
    const mirror = new WindowMirror();
    mirror.apply(fragment({ seq: 2, panelIds: ['panel.new'] }), 'rt-1');
    mirror.apply(fragment({ seq: 1, panelIds: ['panel.stale'] }), 'rt-1'); // older seq, same epoch
    expect(mirror.live()[0]?.panelIds).toEqual(['panel.new']);

    // A NEW incarnation (higher epoch) supersedes even with a lower seq…
    mirror.apply(fragment({ windowEpoch: 2, seq: 1, panelIds: ['panel.reborn'] }), 'rt-2');
    expect(mirror.live()[0]?.panelIds).toEqual(['panel.reborn']);
    // …and a DELAYED fragment from the dead incarnation can never resurrect (the Codex fence).
    mirror.apply(fragment({ windowEpoch: 1, seq: 99, panelIds: ['panel.ghost'] }), 'rt-1');
    expect(mirror.live()[0]?.panelIds).toEqual(['panel.reborn']);
  });

  it('liveEntries expose the HOST-STAMPED runtime id of the latest incarnation (addressing)', () => {
    const mirror = new WindowMirror();
    mirror.apply(fragment({ windowEpoch: 1, seq: 5 }), 'rt-old');
    mirror.apply(fragment({ windowEpoch: 2, seq: 1 }), 'rt-new'); // reborn incarnation
    expect(mirror.liveEntries()).toEqual([
      { fragment: fragment({ windowEpoch: 2, seq: 1 }), runtimeWindowId: 'rt-new' },
    ]);
  });

  it('remove drops a window from the LIVE view only (per-key)', () => {
    const mirror = new WindowMirror();
    mirror.apply(fragment({ savedKey: 'w-a' }), 'rt-a');
    mirror.apply(fragment({ savedKey: 'w-b' }), 'rt-b');
    mirror.remove('w-a');
    expect(mirror.live().map((f) => f.savedKey)).toEqual(['w-b']);
  });

  it('parses only well-formed registry payloads for THIS scope', () => {
    const scope = 'app:default';
    const frag = fragment();
    expect(parseRegistryPayload({ swpRegistry: 'announce', scope }, scope)).toEqual({
      swpRegistry: 'announce',
      scope,
    });
    expect(
      parseRegistryPayload({ swpRegistry: 'windowClosed', scope, savedKey: 'w-a' }, scope)
    ).toEqual({ swpRegistry: 'windowClosed', scope, savedKey: 'w-a' });
    expect(
      parseRegistryPayload({ swpRegistry: 'dismissWindow', scope, savedKey: 'w-a' }, scope)
    ).toEqual({ swpRegistry: 'dismissWindow', scope, savedKey: 'w-a' });
    expect(
      parseRegistryPayload({ swpRegistry: 'dismissWindow', scope, savedKey: 9 }, scope)
    ).toBeNull();
    expect(parseRegistryPayload({ swpRegistry: 'fragment', scope, fragment: frag }, scope)).toEqual(
      { swpRegistry: 'fragment', scope, fragment: frag }
    );

    // Another app/workspace on the same origin shares the broadcast bus but is NOT ours.
    expect(
      parseRegistryPayload({ swpRegistry: 'announce', scope: 'other:default' }, scope)
    ).toBeNull();
    // Non-registry traffic (e.g. move payloads) and malformed fragments are ignored.
    expect(parseRegistryPayload({ swpMove: 'adoptReady', adoptId: 'a' }, scope)).toBeNull();
    expect(parseRegistryPayload(null, scope)).toBeNull();
    expect(
      parseRegistryPayload(
        { swpRegistry: 'fragment', scope, fragment: { savedKey: '', windowEpoch: 1 } },
        scope
      )
    ).toBeNull();
    expect(
      parseRegistryPayload({ swpRegistry: 'windowClosed', scope, savedKey: 7 }, scope)
    ).toBeNull();
  });
});
