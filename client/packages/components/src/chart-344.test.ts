/**
 * #344: a `$` in a data name must reach the `{b}` templates (pie tooltip and label, histogram and
 * heatmap tooltip) as itself. ECharts' `formatTpl` substitutes the name with `String.replace`, so the
 * names are run through ECharts' own `formatTpl` here, not a re-implementation of it.
 */
import { PanelStore } from '@soliscode/connection';
import type { DecodedDelta, DecodedRow } from '@soliscode/connection';
import { format } from 'echarts';
import { describe, expect, it, vi } from 'vitest';

import { createHistogramFeed, createPieFeed } from './chart-stream.js';
import { tplName } from './chart-histogram.js';

// The histogram's intervals are Intl numerals, which carry no `$`; the mock stands in for a bin
// label that does, so the feed's own use of `tplName` is pinned.
vi.mock('./chart-histogram.js', async (importOriginal) => {
  const actual = await importOriginal<typeof import('./chart-histogram.js')>();
  return {
    ...actual,
    binHistogram: () => ({ labels: ['$&'], intervals: ["[$&, $')"], counts: [1], notCounted: 0 }),
  };
});

function delta(partial: Partial<DecodedDelta>): DecodedDelta {
  return { upserts: [], patches: [], deletes: [], moves: [], totalRows: 0, ...partial };
}
function row(index: number, key: string, fields: Record<string, string | number> = {}): DecodedRow {
  return { index, key, fields };
}
function immediateRaf(cb: () => void): void {
  cb();
}

/** What ECharts shows for `{b}: {c}` over one datum: HTML-encoded for a tooltip, raw for a label. */
function shown(name: string, value: number, encode = true): string {
  return format.formatTpl(
    '{b}: {c}',
    { $vars: ['seriesName', 'name', 'value'], name, value },
    encode
  );
}

describe('tplName (#344)', () => {
  it.each(['$&', '$`', "$'", '$$', 'US$ 5', 'no dollar'])(
    '%s survives the {b} substitution',
    (name) => {
      expect(shown(tplName(name), 1)).toBe(`${format.encodeHTML(name)}: 1`);
      expect(shown(tplName(name), 1, false)).toBe(`${name}: 1`);
    }
  );

  it('is needed: unescaped, $& reads as the matched placeholder', () => {
    expect(shown('$&', 1)).toBe('{b0}amp;: 1');
    expect(shown('$&', 1, false)).toBe('{b0}: 1');
  });
});

describe('the feeds name their data through tplName (#344)', () => {
  it('pie: a $ pattern in a category reaches the tooltip as written', () => {
    const store = new PanelStore(immediateRaf);
    const feed = createPieFeed(
      store,
      { category: 'name', value: 'rss' },
      'pie-slices',
      () => ['red'],
      () => undefined
    );
    store.applyDelta(delta({ upserts: [row(0, 'k', { name: 'a$&b', rss: 5 })], totalRows: 1 }));
    const slices = feed.renderData() as { name: string; value: number }[];
    expect(shown(slices[0]?.name ?? '', 5)).toBe('a$&amp;b: 5');
    feed.dispose();
  });

  it('histogram: a $ pattern in an interval reaches the tooltip as written; the axis label is untouched', () => {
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
    expect(shown(bins[0]?.name ?? '', 1)).toBe('[$&amp;, $&#39;): 1');
    expect(feed.optionPatch?.()).toMatchObject({ xAxis: { data: ['$&'] } });
    feed.dispose();
  });
});
