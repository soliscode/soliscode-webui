import { describe, expect, it } from 'vitest';

// Importing SolisChart registers the tree-shaken ECharts modules at load; the parser is exercised
// here, while the canvas-rendering component itself is covered by the dev-harness Playwright e2e.
import { parseChartViewState } from './solis-chart.js';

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
