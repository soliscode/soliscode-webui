import { compile } from '@soliscode/expr';
import { describe, expect, it } from 'vitest';

import {
  buildScopeContext,
  evaluateAction,
  selectionAllows,
  selectionCount,
  selectionRows,
  type SelectionSnapshot,
} from './action-context.js';
import type { ActionModel } from './interpreter.js';

const base = (over: Partial<ActionModel> = {}): ActionModel => ({
  id: 'a',
  label: 'A',
  target: { kind: 'builtin', action: 'settings' },
  ...over,
});

describe('buildScopeContext', () => {
  it('builds the app/panel/view/selection/row context a guard reads', () => {
    const selection: SelectionSnapshot = { count: 2, keys: ['k1', 'k2'], rows: [{ qty: 1 }] };
    const ctx = buildScopeContext({
      appId: 'market',
      panelId: 'panel.x',
      viewId: 'grid',
      selection,
      row: { columns: { qty: 5, symbol: 'AAPL' }, key: 'AAPL' },
    });
    expect(ctx).toEqual({
      app: { id: 'market' },
      panel: { id: 'panel.x' },
      // `refreshable`/`refreshing`/`searchable` default false: a guard over an absent capability must read as
      // "no" rather than as undefined (ADR-0035 slice 4d).
      view: {
        id: 'grid',
        refreshable: false,
        refreshing: false,
        searchable: false,
        columnsChoosable: false,
      },
      selection,
      row: { qty: 5, symbol: 'AAPL', key: 'AAPL' },
    });
  });

  it('reserves `row.key` for the primary key (a `key` column is shadowed; validator forbids it — B5b)', () => {
    const ctx = buildScopeContext({
      appId: 'a',
      row: { columns: { key: 'COLVAL' }, key: 'ROWKEY' },
    });
    expect((ctx['row'] as Record<string, unknown>)['key']).toBe('ROWKEY'); // the primary key always wins
  });

  it('omits absent scope levels', () => {
    expect(buildScopeContext({ appId: 'a' })).toEqual({ app: { id: 'a' } });
  });
});

describe('selectionAllows', () => {
  it('is always true with no requirement', () => {
    expect(selectionAllows(undefined, 0)).toBe(true);
  });
  it('requires at least one row for any spec', () => {
    expect(selectionAllows({ mode: 'multi' }, 0)).toBe(false);
    expect(selectionAllows({ mode: 'multi' }, 1)).toBe(true);
  });
  it('enforces single mode and min/max bounds', () => {
    expect(selectionAllows({ mode: 'single' }, 2)).toBe(false);
    expect(selectionAllows({ mode: 'multi', min: 2 }, 1)).toBe(false);
    expect(selectionAllows({ mode: 'multi', min: 2, max: 3 }, 4)).toBe(false);
    expect(selectionAllows({ mode: 'multi', min: 2, max: 3 }, 3)).toBe(true);
  });
});

describe('evaluateAction', () => {
  it('defaults visible + enabled true with no guards', () => {
    expect(evaluateAction(base(), {})).toEqual({ visible: true, enabled: true });
  });

  it('evaluates visibleWhen / enabledWhen guards against the context', () => {
    const action = base({
      visibleWhen: compile('selection.count > 0'),
      enabledWhen: compile('selection.count == 1'),
    });
    expect(evaluateAction(action, buildScopeContext({ appId: 'a', selection: snap(0) }))).toEqual({
      visible: false,
      enabled: false,
    });
    expect(evaluateAction(action, buildScopeContext({ appId: 'a', selection: snap(1) }))).toEqual({
      visible: true,
      enabled: true,
    });
  });

  it('fails closed (hidden/disabled) when a guard hits a runtime error', () => {
    const action = base({ enabledWhen: compile('row.qty > 0') });
    // No `row` in the context → member access throws → bool() → false → disabled.
    expect(evaluateAction(action, buildScopeContext({ appId: 'a' })).enabled).toBe(false);
  });

  it('factors the selection requirement into enablement using ctx.selection.count', () => {
    const action = base({ selection: { mode: 'multi', min: 2 } });
    expect(
      evaluateAction(action, buildScopeContext({ appId: 'a', selection: snap(1) })).enabled
    ).toBe(false);
    expect(
      evaluateAction(action, buildScopeContext({ appId: 'a', selection: snap(2) })).enabled
    ).toBe(true);
  });

  it('disables a selection-requiring action when the context carries no selection (fail-closed)', () => {
    const action = base({ selection: { mode: 'multi', min: 1 } });
    expect(evaluateAction(action, buildScopeContext({ appId: 'a' })).enabled).toBe(false);
  });
});

function snap(count: number): SelectionSnapshot {
  return { count, keys: [], rows: [] };
}

describe('selectionRows', () => {
  it('returns the selection rows carried in the context', () => {
    const rows = [{ symbol: 'AAA', key: 'AAA' }];
    const ctx = buildScopeContext({ appId: 'a', selection: { count: 1, keys: ['AAA'], rows } });
    expect(selectionRows(ctx)).toEqual(rows);
  });

  it('returns [] when the context carries no selection', () => {
    expect(selectionRows(buildScopeContext({ appId: 'a' }))).toEqual([]);
  });
});

describe('selectionCount', () => {
  it('reports the selection count (which may exceed the resolved rows)', () => {
    const ctx = buildScopeContext({
      appId: 'a',
      selection: { count: 3, keys: ['A', 'B', 'C'], rows: [{ symbol: 'A', key: 'A' }] },
    });
    expect(selectionCount(ctx)).toBe(3);
    expect(selectionRows(ctx)).toHaveLength(1);
  });

  it('returns 0 when the context carries no selection', () => {
    expect(selectionCount(buildScopeContext({ appId: 'a' }))).toBe(0);
  });
});
