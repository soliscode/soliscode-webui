import { describe, expect, it } from 'vitest';

import {
  MAIN_WINDOW_KEY,
  parseWorkspace,
  serializeWorkspace,
  WORKSPACE_DOCUMENT_VERSION,
  type PanelFramework,
  type WorkspaceWindow,
} from './workspace-document.js';

describe('workspace-document (multi-window v2; #34)', () => {
  const layout = { grid: { root: 1 }, panels: { p1: { params: { contentId: 'view.x' } } } };
  const mainWindow: WorkspaceWindow = {
    key: MAIN_WINDOW_KEY,
    layout,
    viewState: { 'p1/view.x': { sort: [{ column: 'price', dir: 'desc' }] } },
    panelFramework: { p1: { linkSources: ['i-red'] } },
  };

  it('round-trips a multi-window document (per-window layout + view + framework state)', () => {
    const secondary: WorkspaceWindow = {
      key: 'w-abc',
      bounds: { x: 10, y: 20, w: 800, h: 600 },
      layout: { grid: { root: 2 }, panels: {} },
      viewState: {},
      panelFramework: {},
    };
    const json = serializeWorkspace([mainWindow, secondary]);
    expect((JSON.parse(json) as { version: number }).version).toBe(WORKSPACE_DOCUMENT_VERSION);
    expect(parseWorkspace(json)).toEqual({ windows: [mainWindow, secondary] });
  });

  it('the SAME panel id may appear in two windows without state collision (per-window scoping)', () => {
    const other: WorkspaceWindow = {
      key: 'w-two',
      layout,
      viewState: { 'p1/view.x': { sort: [] } }, // same panel id, different state
      panelFramework: { p1: { linkSources: ['i-blue'] } },
    };
    const parsed = parseWorkspace(serializeWorkspace([mainWindow, other]));
    expect(parsed?.windows[0]?.panelFramework['p1']?.linkSources).toEqual(['i-red']);
    expect(parsed?.windows[1]?.panelFramework['p1']?.linkSources).toEqual(['i-blue']);
  });

  it('reads a v1 (single-window) envelope as a one-window v2 under w-main', () => {
    const v1 = JSON.stringify({
      version: 1,
      layout,
      viewState: { 'p1/view.x': { a: 1 } },
      panelFramework: { p1: { linkSources: ['i-red'] } },
    });
    expect(parseWorkspace(v1)).toEqual({
      windows: [
        {
          key: MAIN_WINDOW_KEY,
          layout,
          viewState: { 'p1/view.x': { a: 1 } },
          panelFramework: { p1: { linkSources: ['i-red'] } },
        },
      ],
    });
  });

  it('reads a legacy bare-layout document as a one-window v2 with empty state', () => {
    expect(parseWorkspace(JSON.stringify(layout))).toEqual({
      windows: [{ key: MAIN_WINDOW_KEY, layout, viewState: {}, panelFramework: {} }],
    });
  });

  it('keeps only well-formed { linkChannel: string } framework entries', () => {
    const doc = JSON.stringify({
      version: WORKSPACE_DOCUMENT_VERSION,
      windows: [
        {
          key: MAIN_WINDOW_KEY,
          layout,
          viewState: {},
          panelFramework: { good: { linkSources: ['i-blue'] }, bad: { linkChannel: 5 }, junk: 'x' },
        },
      ],
    });
    expect(parseWorkspace(doc)?.windows[0]?.panelFramework).toEqual({
      good: { linkSources: ['i-blue'] },
    });
  });

  it('drops malformed bounds but keeps the window', () => {
    const doc = JSON.stringify({
      version: WORKSPACE_DOCUMENT_VERSION,
      windows: [{ key: 'w-1', layout, bounds: { x: 'left' }, viewState: {}, panelFramework: {} }],
    });
    const parsed = parseWorkspace(doc);
    expect(parsed?.windows[0]?.bounds).toBeUndefined();
    expect(parsed?.windows[0]?.key).toBe('w-1');
  });

  it('returns null for corrupt JSON, foreign versions, or a malformed window entry', () => {
    expect(parseWorkspace('{not json')).toBeNull();
    expect(parseWorkspace('null')).toBeNull();
    expect(parseWorkspace('42')).toBeNull();
    expect(parseWorkspace(JSON.stringify({ version: 3, windows: [] }))).toBeNull();
    expect(
      parseWorkspace(JSON.stringify({ version: 2, windows: [{ key: '', layout }] }))
    ).toBeNull();
    expect(parseWorkspace(JSON.stringify({ version: 2, windows: [{ key: 'w-1' }] }))).toBeNull();
    expect(parseWorkspace(JSON.stringify({ version: 2, windows: 'nope' }))).toBeNull();
  });
});

describe('panelFramework carries panel-scope settings (ADR-0028, #146)', () => {
  const round = (framework: Record<string, unknown>): Record<string, PanelFramework> =>
    parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [{ key: MAIN_WINDOW_KEY, layout: {}, viewState: {}, panelFramework: framework }],
      })
    )?.windows[0]?.panelFramework ?? {};

  it('preserves a settings map alongside a channel', () => {
    expect(round({ 'panel.a': { linkSources: ['i-red'], settings: { 'x.y': 3 } } })).toEqual({
      'panel.a': { linkSources: ['i-red'], settings: { 'x.y': 3 } },
    });
  });

  it('keeps a SETTINGS-ONLY entry', () => {
    // The pre-ADR reader kept an entry only if it had a string linkChannel, so a panel whose only
    // framework state is its overrides would have been dropped on every reload — silently.
    expect(round({ 'panel.a': { settings: { 'x.y': 3 } } })).toEqual({
      'panel.a': { settings: { 'x.y': 3 } },
    });
  });

  it('keeps a valid channel when the settings map is malformed, and vice versa', () => {
    // Field-wise, not entry-wise: one bad field must not take the other down with it.
    expect(round({ 'panel.a': { linkSources: ['i-red'], settings: 'nope' } })).toEqual({
      'panel.a': { linkSources: ['i-red'] },
    });
    expect(round({ 'panel.b': { linkChannel: 7, settings: { 'x.y': 1 } } })).toEqual({
      'panel.b': { settings: { 'x.y': 1 } },
    });
  });

  it('round-trips a kept link value, and keeps a linkKept-ONLY entry (ADR-0050 D3)', () => {
    // An unlinked panel's only framework state may be what it keeps; dropping such an entry would lose
    // the instrument on every reload. Mutation: leave linkKept out of the entry guard → this fails.
    const linkKept = { view0: [{ type: 'fdc3.instrument', values: { 'id.ticker': 'SIM7' } }] };
    expect(round({ 'panel.ladder': { linkKept } })).toEqual({ 'panel.ladder': { linkKept } });
  });

  it("drops a linkKept that breaks a bound, and keeps the entry's other fields", () => {
    const bad = { view0: [{ type: 'fdc3.instrument', values: { 'id.ticker': 'x'.repeat(129) } }] };
    expect(round({ 'panel.ladder': { linkSources: ['i-w'], linkKept: bad } })).toEqual({
      'panel.ladder': { linkSources: ['i-w'] },
    });
  });

  it('drops an entry with neither field, and an array masquerading as a settings map', () => {
    expect(round({ 'panel.a': { settings: ['x'] }, 'panel.b': {}, 'panel.c': null })).toEqual({});
  });

  it('drops an empty settings map rather than persisting noise', () => {
    expect(round({ 'panel.a': { linkSources: ['i-red'], settings: {} } })).toEqual({
      'panel.a': { linkSources: ['i-red'] },
    });
  });
});

describe('panel instance ids in the document (ADR-0031)', () => {
  it('keeps an entry whose ONLY field is the instance id', () => {
    // The common case, and the one a guard forgets: a panel with no channel and no settings. Before
    // ADR-0031 such an entry had nothing worth keeping, so the guard dropped it — carrying the id
    // without extending the guard would mint an identity, save it, and lose it on the next load.
    // Links would survive a save and vanish on reload, with nothing wrong at the linking layer.
    const parsed = parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [
          {
            key: 'w-main',
            layout: {},
            viewState: {},
            panelFramework: { p1: { instanceId: 'i-1' } },
          },
        ],
      })
    );

    expect(parsed?.windows[0]?.panelFramework['p1']).toEqual({ instanceId: 'i-1' });
  });

  it('refuses a duplicate instance id within a window, keeping the first', () => {
    // Two panels sharing an identity would share one link channel — the failure the instance id
    // exists to prevent, arriving through a file rather than through the move protocol. A hand-edited
    // or half-merged document is the realistic source.
    const parsed = parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [
          {
            key: 'w-main',
            layout: {},
            viewState: {},
            panelFramework: {
              p1: { instanceId: 'i-dup', linkSources: ['i-red'] },
              p2: { instanceId: 'i-dup' },
            },
          },
        ],
      })
    );

    expect(parsed?.windows[0]?.panelFramework['p1']?.instanceId).toBe('i-dup');
    expect(parsed?.windows[0]?.panelFramework['p2']?.instanceId).toBeUndefined();
    // p1 keeps the rest of its state; p2 had nothing else, so it contributes no entry at all.
    expect(parsed?.windows[0]?.panelFramework['p1']?.linkSources).toEqual(['i-red']);
    expect(parsed?.windows[0]?.panelFramework['p2']).toBeUndefined();
  });

  it('drops a malformed instance id without taking the rest of the entry with it', () => {
    const parsed = parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [
          {
            key: 'w-main',
            layout: {},
            viewState: {},
            panelFramework: { p1: { instanceId: 42, settings: { a: 1 } }, p2: { instanceId: '' } },
          },
        ],
      })
    );

    expect(parsed?.windows[0]?.panelFramework['p1']).toEqual({ settings: { a: 1 } });
    expect(parsed?.windows[0]?.panelFramework['p2']).toBeUndefined();
  });

  it('drops a legacy `linkChannel` — the one-way migration, not a silent carry', () => {
    // ADR-0031 chose to lose colour-channel membership rather than convert a channel of n members
    // into the faithful mesh of n(n-1) directed edges. Panels come back unlinked, which is the
    // documented outcome; carrying the field forward would leave dead state in every document.
    const parsed = parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [
          {
            key: 'w-main',
            layout: {},
            viewState: {},
            panelFramework: { p1: { linkChannel: 'red', instanceId: 'i-1' } },
          },
        ],
      })
    );

    expect(parsed?.windows[0]?.panelFramework['p1']).toEqual({ instanceId: 'i-1' });
  });

  it('de-dupes and cleans linkSources — a repeat would strand a membership', () => {
    // The sink joins a source's channel once per edge and leaves once; a duplicate entry would leave
    // a membership behind that the sink no longer believes it has, fanning context at a panel that
    // thinks it unlinked.
    const parsed = parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [
          {
            key: 'w-main',
            layout: {},
            viewState: {},
            panelFramework: {
              p1: { linkSources: ['i-a', 'i-a', 'i-b'] },
              p2: { linkSources: ['i-c', 42, '', null] },
              p3: { linkSources: [] },
              p4: { linkSources: 'i-a' },
            },
          },
        ],
      })
    );

    const framework = parsed?.windows[0]?.panelFramework;
    expect(framework?.['p1']?.linkSources).toEqual(['i-a', 'i-b']);
    expect(framework?.['p2']?.linkSources).toEqual(['i-c']); // non-strings and empties dropped
    expect(framework?.['p3']).toBeUndefined(); // an empty list is no list
    expect(framework?.['p4']).toBeUndefined(); // not an array at all
  });

  it('lets the SAME instance id appear in two different windows', () => {
    // The de-dupe is per window, deliberately: a moved panel is briefly present in the source's
    // retained fragment and the target's live one, and rejecting that would delete the identity of
    // the panel that just moved.
    const parsed = parseWorkspace(
      JSON.stringify({
        version: 2,
        windows: [
          {
            key: 'w-main',
            layout: {},
            viewState: {},
            panelFramework: { p1: { instanceId: 'i-1' } },
          },
          { key: 'w-2', layout: {}, viewState: {}, panelFramework: { p1: { instanceId: 'i-1' } } },
        ],
      })
    );

    expect(parsed?.windows[0]?.panelFramework['p1']?.instanceId).toBe('i-1');
    expect(parsed?.windows[1]?.panelFramework['p1']?.instanceId).toBe('i-1');
  });
});
