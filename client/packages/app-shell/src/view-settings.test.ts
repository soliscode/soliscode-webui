import { describe, expect, it } from 'vitest';

import type { LayoutNode, PanelModel, ViewModel } from './interpreter.js';
import {
  asFlashDuration,
  asQuickSearchEnabled,
  hostedViewTypes,
  panelSettingApplies,
} from './view-settings.js';

const view = (id: string, type: string): ViewModel => ({
  id,
  title: id,
  type,
  columns: [],
  defaultSort: [],
});

const leaf = (v: ViewModel): LayoutNode => ({ kind: 'view', view: v });

const panel = (layout: LayoutNode): PanelModel =>
  ({ id: 'panel.p', title: 'P', layout, requiredRoles: [] }) as unknown as PanelModel;

describe('hostedViewTypes', () => {
  it('collects every leaf type in a split, deduped', () => {
    const split: LayoutNode = {
      kind: 'split',
      direction: 'row',
      children: [
        { size: 1, node: leaf(view('t1', 'table')) },
        { size: 1, node: leaf(view('c1', 'chart')) },
        { size: 1, node: leaf(view('t2', 'table')) },
      ],
    };
    expect([...hostedViewTypes(panel(split))].sort()).toEqual(['chart', 'table']);
  });

  it('handles a single-view panel', () => {
    expect([...hostedViewTypes(panel(leaf(view('g', 'gauge'))))]).toEqual(['gauge']);
  });
});

describe('panelSettingApplies', () => {
  const TABLE = new Set(['table']);
  const CHART = new Set(['chart']);

  it('offers the grid settings to a panel hosting a table', () => {
    expect(panelSettingApplies('grid.flashDurationMs', TABLE)).toBe(true);
    expect(panelSettingApplies('grid.quickSearch', TABLE)).toBe(true);
  });

  it('withholds them from a chart-only panel — the whole point of the rule', () => {
    // A panel-scoped declaration is app-wide, so without this the demo's chart, gauge and pie panels
    // would each offer two grid settings that nothing in them reads.
    expect(panelSettingApplies('grid.flashDurationMs', CHART)).toBe(false);
    expect(panelSettingApplies('grid.quickSearch', CHART)).toBe(false);
  });

  it('offers them to a MIXED panel, because one of its views does consume them', () => {
    expect(panelSettingApplies('grid.quickSearch', new Set(['chart', 'table']))).toBe(true);
  });

  it('always applies framework panel-chrome settings, whatever the panel hosts', () => {
    expect(panelSettingApplies('chrome.panel-header.labelStyle', CHART)).toBe(true);
    expect(panelSettingApplies('chrome.panel-header.labelStyle', new Set())).toBe(true);
  });

  it('withholds an app setting no view type claims', () => {
    // Fail closed: an app can declare any panel-scoped id, and one nothing consumes is exactly the
    // "control that appears to work and changes nothing" this filter exists to remove.
    expect(panelSettingApplies('acme.whatever', TABLE)).toBe(false);
  });

  it('is not fooled by a `chrome.` id outside the panel-header namespace', () => {
    // `chrome.topbar.pins` is a global/app setting; matching on a bare `chrome.` prefix would let a
    // future topbar setting appear in every panel popover.
    expect(panelSettingApplies('chrome.topbar.pins', TABLE)).toBe(false);
  });
});

// These two ids are APP-declared, so nothing guarantees the stored value's type: `get<T>` is an
// assertion, not a check, and a document may declare `grid.flashDurationMs` as a string. Raised in MR
// re-review. The rule is the same as for a missing declaration — fall back to the built-in.
describe('asFlashDuration', () => {
  it('keeps a finite non-negative number, including 0 (which disables the flash)', () => {
    expect(asFlashDuration(250)).toBe(250);
    expect(asFlashDuration(0)).toBe(0);
  });

  it('rejects a mis-declared value rather than handing it to setTimeout', () => {
    // `setTimeout(…, 'fast')` and `setTimeout(…, NaN)` both fire immediately — a 0 ms flash for a
    // value that was never a duration.
    expect(asFlashDuration('fast')).toBeUndefined();
    expect(asFlashDuration(Number.NaN)).toBeUndefined();
    expect(asFlashDuration(Number.POSITIVE_INFINITY)).toBeUndefined();
    expect(asFlashDuration(-1)).toBeUndefined();
    expect(asFlashDuration(undefined)).toBeUndefined();
    expect(asFlashDuration(null)).toBeUndefined();
    expect(asFlashDuration(true)).toBeUndefined();
  });
});

describe('asQuickSearchEnabled', () => {
  it('passes a real boolean through', () => {
    expect(asQuickSearchEnabled(true)).toBe(true);
    expect(asQuickSearchEnabled(false)).toBe(false);
  });

  it('is not truthiness — a mis-declared "no" must not turn the bar ON', () => {
    // The failure that makes this worth a function: a user asking to hide the bar would get it shown,
    // and the grid's boolean field would then hold a string.
    expect(asQuickSearchEnabled('no')).toBe(true); // the DEFAULT, not the truthy string
    expect(asQuickSearchEnabled('')).toBe(true);
    expect(asQuickSearchEnabled(0)).toBe(true);
    expect(asQuickSearchEnabled(undefined)).toBe(true);
  });
});
