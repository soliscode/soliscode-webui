import { describe, expect, it } from 'vitest';

import type { LayoutNode, PanelModel, ViewModel } from './interpreter.js';
import { createPackRegistry } from './packs.js';
import {
  CONSUMED_BY_VIEW_TYPE,
  asFlashDuration,
  consumedSettings,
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
  });

  it('withholds them from a chart-only panel — the whole point of the rule', () => {
    // A panel-scoped declaration is app-wide, so without this the demo's chart, gauge and pie panels
    // would each offer a grid setting that nothing in them reads.
    expect(panelSettingApplies('grid.flashDurationMs', CHART)).toBe(false);
  });

  it('offers them to a MIXED panel, because one of its views does consume them', () => {
    expect(panelSettingApplies('grid.flashDurationMs', new Set(['chart', 'table']))).toBe(true);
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

describe('consumed settings (ADR-0045 D6/D7, #273)', () => {
  it("the core list is the shared fixture the server's ViewTypeCatalog reads", async () => {
    const { readFileSync } = await import('node:fs');
    const { dirname, join } = await import('node:path');
    const { fileURLToPath } = await import('node:url');
    const file = join(
      dirname(fileURLToPath(import.meta.url)),
      '../../../../metadata/vectors/view-types/consumed-settings.json'
    );
    const fixture = (
      JSON.parse(readFileSync(file, 'utf8')) as {
        consumedSettings: Record<string, string[]>;
      }
    ).consumedSettings;
    for (const [type, ids] of Object.entries(fixture)) {
      expect(consumedSettings(type)).toEqual(ids);
    }
    // ...and the client lists no core type the fixture does not.
    for (const type of CONSUMED_BY_VIEW_TYPE.keys()) {
      expect(Object.keys(fixture)).toContain(type);
    }
  });

  it("a pack type consumes its declaration's settings, and its panel lists them", () => {
    // Registered as every pack is: from the window's index (ADR-0046 D6).
    const packs = createPackRegistry();
    packs.applyIndex({
      ok: true,
      index: {
        operator: [
          {
            bundle: null,
            problem: null,
            declaration: {
              id: 'probe',
              version: '1.0.0',
              contract: 1,
              viewTypes: [
                {
                  name: 'bars',
                  title: 'Bars',
                  data: { mode: 'rows' },
                  slots: { a: { types: ['string'] } },
                  settings: [{ id: 'probe.upColor', type: 'color', scopes: ['panel'] }],
                },
              ],
            },
          },
        ],
      },
    });
    expect(consumedSettings('probe.bars', packs)).toEqual(['probe.upColor']);
    expect(panelSettingApplies('probe.upColor', new Set(['probe.bars']), packs)).toBe(true);
    expect(panelSettingApplies('probe.upColor', new Set(['table']), packs)).toBe(false);
  });
});
