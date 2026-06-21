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

  it('reads a numeric zoom window and a string visibleSeries list', () => {
    expect(
      parseChartViewState({ zoom: { start: 10, end: 90 }, visibleSeries: ['a', 'b'] })
    ).toEqual({ zoom: { start: 10, end: 90 }, visibleSeries: ['a', 'b'] });
  });

  it('ignores a malformed zoom and a non-string-array visibleSeries', () => {
    expect(parseChartViewState({ zoom: { start: '10', end: 90 } })).toEqual({});
    expect(parseChartViewState({ zoom: 5 })).toEqual({});
    expect(parseChartViewState({ visibleSeries: ['a', 3] })).toEqual({});
    expect(parseChartViewState({ visibleSeries: 'a' })).toEqual({});
  });

  it('keeps the valid axis when the other is malformed', () => {
    expect(parseChartViewState({ zoom: { start: 0, end: 100 }, visibleSeries: 7 })).toEqual({
      zoom: { start: 0, end: 100 },
    });
  });
});
