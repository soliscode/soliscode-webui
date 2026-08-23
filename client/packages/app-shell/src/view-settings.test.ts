import { describe, expect, it } from 'vitest';

import type { LayoutNode, PanelModel, ViewModel } from './interpreter.js';
import { hostedViewTypes, panelSettingApplies } from './view-settings.js';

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
