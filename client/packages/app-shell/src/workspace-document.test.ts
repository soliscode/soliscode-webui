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
    panelFramework: { p1: { linkChannel: 'red' } },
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
      panelFramework: { p1: { linkChannel: 'blue' } },
    };
    const parsed = parseWorkspace(serializeWorkspace([mainWindow, other]));
    expect(parsed?.windows[0]?.panelFramework['p1']?.linkChannel).toBe('red');
    expect(parsed?.windows[1]?.panelFramework['p1']?.linkChannel).toBe('blue');
  });

  it('reads a v1 (single-window) envelope as a one-window v2 under w-main', () => {
    const v1 = JSON.stringify({
      version: 1,
      layout,
      viewState: { 'p1/view.x': { a: 1 } },
      panelFramework: { p1: { linkChannel: 'red' } },
    });
    expect(parseWorkspace(v1)).toEqual({
      windows: [
        {
          key: MAIN_WINDOW_KEY,
          layout,
          viewState: { 'p1/view.x': { a: 1 } },
          panelFramework: { p1: { linkChannel: 'red' } },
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
          panelFramework: { good: { linkChannel: 'blue' }, bad: { linkChannel: 5 }, junk: 'x' },
        },
      ],
    });
    expect(parseWorkspace(doc)?.windows[0]?.panelFramework).toEqual({
      good: { linkChannel: 'blue' },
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
    expect(round({ 'panel.a': { linkChannel: 'red', settings: { 'x.y': 3 } } })).toEqual({
      'panel.a': { linkChannel: 'red', settings: { 'x.y': 3 } },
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
    expect(round({ 'panel.a': { linkChannel: 'red', settings: 'nope' } })).toEqual({
      'panel.a': { linkChannel: 'red' },
    });
    expect(round({ 'panel.b': { linkChannel: 7, settings: { 'x.y': 1 } } })).toEqual({
      'panel.b': { settings: { 'x.y': 1 } },
    });
  });

  it('drops an entry with neither field, and an array masquerading as a settings map', () => {
    expect(round({ 'panel.a': { settings: ['x'] }, 'panel.b': {}, 'panel.c': null })).toEqual({});
  });

  it('drops an empty settings map rather than persisting noise', () => {
    expect(round({ 'panel.a': { linkChannel: 'red', settings: {} } })).toEqual({
      'panel.a': { linkChannel: 'red' },
    });
  });
});
