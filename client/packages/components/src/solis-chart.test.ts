import { describe, expect, it } from 'vitest';

// Importing SolisChart registers the tree-shaken ECharts modules at load; the parser is exercised
// here, while the canvas-rendering component itself is covered by the dev-harness Playwright e2e.
import { hiddenFromOption, parseChartViewState } from './solis-chart.js';

describe('parseChartViewState', () => {
  it('returns an empty state for non-objects', () => {
    expect(parseChartViewState(undefined)).toEqual({});
    expect(parseChartViewState(null)).toEqual({});
    expect(parseChartViewState(42)).toEqual({});
    expect(parseChartViewState('x')).toEqual({});
  });

  it('reads a numeric zoom window and a string hiddenSeries list', () => {
    expect(parseChartViewState({ zoom: { start: 10, end: 90 }, hiddenSeries: ['a', 'b'] })).toEqual(
      { zoom: { start: 10, end: 90 }, hiddenSeries: ['a', 'b'] }
    );
  });

  it('ignores a malformed zoom and a non-string-array hiddenSeries', () => {
    expect(parseChartViewState({ zoom: { start: '10', end: 90 } })).toEqual({});
    expect(parseChartViewState({ zoom: 5 })).toEqual({});
    expect(parseChartViewState({ hiddenSeries: ['a', 3] })).toEqual({});
    expect(parseChartViewState({ hiddenSeries: 'a' })).toEqual({});
  });

  it('DROPS a legacy visibleSeries allowlist (#111 — the poison-prone shape is not migrated)', () => {
    // An allowlist saved against a transient/re-pointed legend hid every future series; healing
    // beats preserving a hidden set the shape cannot express safely.
    expect(parseChartViewState({ visibleSeries: [] })).toEqual({});
    expect(parseChartViewState({ visibleSeries: ['a'] })).toEqual({});
    expect(parseChartViewState({ zoom: { start: 0, end: 100 }, visibleSeries: ['a'] })).toEqual({
      zoom: { start: 0, end: 100 },
    });
  });

  it('keeps the valid axis when the other is malformed', () => {
    expect(parseChartViewState({ zoom: { start: 0, end: 100 }, hiddenSeries: 7 })).toEqual({
      zoom: { start: 0, end: 100 },
    });
  });
});

describe('hiddenFromOption (#111 — the capture core)', () => {
  it('captures toggled-off names on the STATIC shape (legend.data + series both present)', () => {
    expect(
      hiddenFromOption({
        legend: [{ selected: { a: true, b: false } }],
        series: [
          { id: 'a', name: 'a' },
          { id: 'b', name: 'b' },
        ],
      })
    ).toEqual(['b']);
  });

  it('captures on the FAN-OUT shape (legend.data absent — names come from the SERIES list)', () => {
    // ECharts never writes auto-derived legend names back into the option; the review of !303
    // caught the old legend.data intersection returning [] here — a silent no-op on exactly the
    // seriesKey charts the issue was filed against.
    expect(
      hiddenFromOption({
        legend: [{ selected: { SIM00000: false, SIM00001: true } }],
        series: [
          { id: 'SIM00000', name: 'SIM00000' },
          { id: 'SIM00001', name: 'SIM00001' },
        ],
      })
    ).toEqual(['SIM00000']);
  });

  it('drops an off-entry for a DEPARTED series (name intersection)', () => {
    expect(
      hiddenFromOption({
        legend: [{ selected: { gone: false, here: false } }],
        series: [{ id: 'here', name: 'here' }],
      })
    ).toEqual(['here']);
  });

  it('returns undefined for a TRANSIENT legend (no current series) — never a clobbering []', () => {
    expect(hiddenFromOption({ legend: [{ selected: { a: false } }], series: [] })).toBeUndefined();
    expect(hiddenFromOption({ legend: [{ selected: { a: false } }] })).toBeUndefined();
  });

  it('returns undefined when nothing was ever toggled (no selection map)', () => {
    expect(hiddenFromOption({ series: [{ id: 'a' }] })).toBeUndefined();
    expect(hiddenFromOption({})).toBeUndefined();
  });
});
