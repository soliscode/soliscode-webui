/**
 * #344, #349: a data name must reach the pie's tooltip and label, and the histogram's and heatmap's
 * tooltips, as itself. ECharts' `{b}` templates read a `$&` or a later placeholder (`{c0}`) in a name
 * as template syntax, so the options use function formatters, and a tooltip formatter's return value
 * is inserted as raw HTML, so it HTML-encodes its own text. The encoding is checked against ECharts'
 * own `encodeHTML` and against the browser's HTML parser.
 */
import { PanelStore } from '@soliscode/connection';
import type { DecodedDelta, DecodedRow } from '@soliscode/connection';
import type { DefaultLabelFormatterCallbackParams } from 'echarts';
import { format } from 'echarts';
import { describe, expect, it, vi } from 'vitest';

import type { ChartViewConfig } from './chart-config.js';
import { buildChartOption, nameTooltip, nameValueTooltip, tooltipText } from './chart-options.js';
import { createHistogramFeed, createPieFeed } from './chart-stream.js';

// The histogram's intervals are Intl numerals, which carry no template syntax; the mock stands in for
// a bin label that does, so the feed's naming is pinned.
vi.mock('./chart-histogram.js', async (importOriginal) => ({
  ...(await importOriginal()),
  binHistogram: () => ({ labels: ['{c0}'], intervals: ['[{c0}, $&)'], counts: [1], notCounted: 0 }),
}));

const HOSTILE = [
  '{c0}',
  '{b0}',
  '{a}',
  '{@value}',
  '{@[0]}',
  '{s|rich}',
  '$&',
  '$`',
  "$'",
  '$$',
  'US$ 5',
  '<img src=x onerror=alert(1)>',
  '"quoted" & \'single\'',
  '&amp; already',
  '</div><script>alert(1)</script>',
  'no syntax',
  '',
];

function datum(name: string, value: unknown): DefaultLabelFormatterCallbackParams {
  return { name, value } as DefaultLabelFormatterCallbackParams;
}

/** The body the browser's HTML parser makes of tooltip HTML. */
function parsed(html: string): HTMLElement {
  return new DOMParser().parseFromString(`<!doctype html><body>${html}`, 'text/html').body;
}

/** What a browser shows for tooltip HTML: the text the parser reads back out of it. */
function rendered(html: string): string {
  return parsed(html).textContent;
}

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}
function row(index: number, key: string, fields: Record<string, string | number> = {}): DecodedRow {
  return { index, key, fields };
}
function immediateRaf(cb: () => void): void {
  cb();
}

describe('tooltipText (#349)', () => {
  it.each(HOSTILE)('%s encodes as ECharts encodes, and renders as itself', (text) => {
    expect(tooltipText(text)).toBe(format.encodeHTML(text));
    expect(rendered(tooltipText(text))).toBe(text);
  });

  it('leaves no markup: a hostile name renders no element', () => {
    const body = parsed(tooltipText('<img src=x onerror=alert(1)></div><script>alert(1)</script>'));
    expect(body.children).toHaveLength(0);
    expect(parsed('<img src=x>').children).toHaveLength(1);
  });
});

describe('the tooltip formatters (#349)', () => {
  it.each(HOSTILE)('name: value shows %s as written', (name) => {
    expect(rendered(nameValueTooltip(datum(name, 5)))).toBe(`${name}: 5`);
  });

  it.each(HOSTILE)('name shows %s as written', (name) => {
    expect(rendered(nameTooltip(datum(name, [0, 0, 1, 1])))).toBe(name);
  });

  it('is needed: the {b}: {c} template reads a {c0} in the name as the value', () => {
    const tpl = format.formatTpl(
      '{b}: {c}',
      { $vars: ['seriesName', 'name', 'value'], name: '{c0}', value: 5 },
      true
    );
    expect(tpl).toBe('5: {c0}');
  });

  it('an item tooltip takes one datum; an array shows its first, an empty one nothing', () => {
    expect(nameValueTooltip([datum('a', 1), datum('b', 2)])).toBe('a: 1');
    expect(nameTooltip([datum('a', 1), datum('b', 2)])).toBe('a');
    expect(nameValueTooltip([])).toBe('');
    expect(nameTooltip([])).toBe('');
  });

  it('name: value shows a value that is not a number or string as blank', () => {
    expect(nameValueTooltip(datum('a', [0, 1]))).toBe('a: ');
    expect(nameValueTooltip(datum('a', '7'))).toBe('a: 7');
  });
});

function config(
  partial: Partial<ChartViewConfig> & Pick<ChartViewConfig, 'chartType'>
): ChartViewConfig {
  return { series: [], xAxis: { column: 'ts', type: 'time' }, historyDepth: 100, ...partial };
}

describe('the options use the formatters (#349)', () => {
  it('pie: the tooltip encodes, the label returns the name as is', () => {
    const option = buildChartOption(
      config({ chartType: 'pie', pie: { category: 'name', value: 'v', limit: 10 } })
    );
    expect(option.tooltip).toEqual({ trigger: 'item', formatter: nameValueTooltip });
    const series = option.series as { label?: { formatter?: (p: unknown) => string } }[];
    expect(series[0]?.label?.formatter?.(datum('<b>{c0}{@value}</b>', 5))).toBe(
      '<b>{c0}{@value}</b>'
    );
  });
});

describe('the feeds name their data as plain text (#349)', () => {
  it('pie: a category with template syntax reaches the tooltip as written', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      { category: 'name', value: 'rss' },
      'pie-slices',
      () => ['red'],
      () => undefined
    );
    store.applyDelta(
      delta({ upserts: [row(0, 'k', { name: '{c0} a$&b', rss: 5 })], totalRows: 1 })
    );
    const slices = feed.renderData() as { name: string; value: number }[];
    expect(slices[0]?.name).toBe('{c0} a$&b');
    expect(rendered(nameValueTooltip(datum(slices[0]?.name ?? '', slices[0]?.value)))).toBe(
      '{c0} a$&b: 5'
    );
    feed.dispose();
  });

  it('histogram: an interval with template syntax reaches the tooltip as written', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createHistogramFeed(
      store,
      { column: 'v', bins: 1 },
      'h',
      'no-data',
      () => undefined,
      () => undefined
    );
    const bins = feed.renderData() as { name: string; value: number }[];
    expect(bins[0]?.name).toBe('[{c0}, $&)');
    expect(rendered(nameValueTooltip(datum(bins[0]?.name ?? '', bins[0]?.value)))).toBe(
      '[{c0}, $&): 1'
    );
    expect(feed.optionPatch?.()).toMatchObject({ xAxis: { data: ['{c0}'] } });
    feed.dispose();
  });
});
