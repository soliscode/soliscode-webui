/**
 * The TS half of the chart-type / gauge-binding cross-language contract (#122/#123): every case in
 * `metadata/vectors/charts/` is fed to {@link interpret}, and the FIRST panel's first chart view's
 * `chartConfig` is asserted against the shared `client` expectation. The Java `ChartsVectorTest`
 * runs the SAME cases against their `server` expectation; neither side may drift from the corpus.
 *
 * This pins: the known chart-type list on both sides; the deliberate divergences (server rejects at
 * publish where the client stays lenient per ADR-0015 minor tolerance — the 1.3 version fence,
 * composite keys); and the #123 unsupported-type contract (an unknown declared chartType is carried
 * on `unsupportedChartType` for the explicit placeholder — never silently coerced to line).
 */
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

import { describe, expect, it } from 'vitest';

import type { ChartViewConfig } from '@soliscode/components';

import { parseAppModel, type LayoutNode } from './interpreter.js';

const VECTOR_DIR = join(
  dirname(fileURLToPath(import.meta.url)),
  '../../../../metadata/vectors/charts'
);

interface ChartCase {
  name: string;
  metadata: Record<string, unknown>;
  client: {
    chartType?: string;
    unsupportedChartType?: string;
    gaugeKeyValue?: string;
    gaugeColumn?: string;
    gaugeKeyColumn?: string;
    gaugeMin?: number;
    gaugeMax?: number;
    gaugeBindingAbsent?: boolean;
    unsupportedChartTypeAbsent?: boolean;
    pieCategory?: string;
    pieValue?: string;
    pieLimit?: number;
    pieBindingAbsent?: boolean;
    titlePosition?: string;
    /** The resolved x-axis kind (T21/#137) — fail-closed, so an unknown declaration is pinned too. */
    xAxisType?: string;
    /** The declared range normalized to the axis's own span units (T22/#137). */
    xAxisRangeSpan?: number;
    /** The range was dropped: unparseable, out of version, or on an axis kind that takes none. */
    xAxisRangeSpanAbsent?: boolean;
    /** The selectable range list, normalized to spans in the author's order (T24/#137). */
    xAxisRangeSpans?: number[];
    xAxisRangeSpansAbsent?: boolean;
    /** #280: the interpreter's single-site guard drops refused keys (components/frontend/charts.md). */
    xAxisColumn?: string;
    seriesKeyAbsent?: boolean;
    seriesCapAbsent?: boolean;
    maxPointsAbsent?: boolean;
    seriesCount?: number;
    /** Each series' stack group in order, `null` for none (T26). */
    seriesStacks?: (string | null)[];
    /** Each series' y axis in order, always materialized (T27). */
    seriesYAxes?: string[];
    yAxesAbsent?: boolean;
    yAxesLeftName?: string;
    yAxesLeftNameAbsent?: boolean;
    yAxesRightName?: string;
    scatterLabel?: string;
    scatterLabelAbsent?: boolean;
    /** No scatter binding: a `scatter` block on another chart type is ignored (#343). */
    scatterBindingAbsent?: boolean;
    scatterLimit?: number;
    histogramColumn?: string;
    histogramBins?: number;
    histogramMin?: number;
    histogramMax?: number;
    histogramRangeAbsent?: boolean;
    histogramLimit?: number;
    histogramBindingAbsent?: boolean;
    heatmapX?: string;
    heatmapY?: string;
    heatmapValue?: string;
    heatmapMin?: number;
    heatmapMax?: number;
    heatmapRangeAbsent?: boolean;
    heatmapLimit?: number;
    heatmapBindingAbsent?: boolean;
  };
}

interface VectorFile {
  cases: ChartCase[];
}

/** The first chart view's config in the first panel's layout (depth-first). */
function firstChartConfig(node: LayoutNode): ChartViewConfig | undefined {
  if (node.kind === 'view') {
    return node.view.chartConfig;
  }
  for (const child of node.children) {
    const found = firstChartConfig(child.node);
    if (found !== undefined) {
      return found;
    }
  }
  return undefined;
}

describe('charts vectors (cross-language contract, #122/#123)', () => {
  const files = readdirSync(VECTOR_DIR).filter((f) => f.endsWith('.json'));
  expect(files.length).toBeGreaterThan(0);

  for (const file of files) {
    const doc = JSON.parse(readFileSync(join(VECTOR_DIR, file), 'utf8')) as VectorFile;
    for (const vector of doc.cases) {
      it(vector.name, () => {
        const model = parseAppModel(JSON.stringify(vector.metadata));
        const panel = [...model.panels.values()][0];
        if (panel === undefined) {
          throw new Error('vector metadata produced no panel');
        }
        const config = firstChartConfig(panel.layout);
        if (config === undefined) {
          throw new Error('vector metadata produced no chart view');
        }
        const want = vector.client;
        if (want.chartType !== undefined) {
          expect(config.chartType).toBe(want.chartType);
        }
        if (want.unsupportedChartType !== undefined) {
          expect(config.unsupportedChartType).toBe(want.unsupportedChartType);
        }
        if (want.gaugeKeyValue !== undefined) {
          expect(config.gauge?.keyValue).toBe(want.gaugeKeyValue);
        }
        if (want.gaugeColumn !== undefined) {
          expect(config.gauge?.column).toBe(want.gaugeColumn);
        }
        if (want.gaugeKeyColumn !== undefined) {
          expect(config.gauge?.keyColumn).toBe(want.gaugeKeyColumn);
        }
        if (want.gaugeMin !== undefined) {
          expect(config.gauge?.min).toBe(want.gaugeMin);
        }
        if (want.gaugeMax !== undefined) {
          expect(config.gauge?.max).toBe(want.gaugeMax);
        }
        if (want.gaugeBindingAbsent === true) {
          expect(config.gauge).toBeUndefined();
        }
        if (want.unsupportedChartTypeAbsent === true) {
          expect(config.unsupportedChartType).toBeUndefined();
        }
        if (want.xAxisType !== undefined) {
          expect(config.xAxis.type).toBe(want.xAxisType);
        }
        if (want.xAxisRangeSpan !== undefined) {
          expect(config.xAxis.rangeSpan).toBe(want.xAxisRangeSpan);
        }
        if (want.xAxisRangeSpanAbsent === true) {
          expect(config.xAxis.rangeSpan).toBeUndefined();
        }
        if (want.xAxisRangeSpans !== undefined) {
          expect(config.xAxis.rangeSpans).toEqual(want.xAxisRangeSpans);
        }
        if (want.xAxisRangeSpansAbsent === true) {
          expect(config.xAxis.rangeSpans).toBeUndefined();
        }
        if (want.pieCategory !== undefined) {
          expect(config.pie?.category).toBe(want.pieCategory);
        }
        if (want.pieValue !== undefined) {
          expect(config.pie?.value).toBe(want.pieValue);
        }
        if (want.pieLimit !== undefined) {
          expect(config.pie?.limit).toBe(want.pieLimit);
        }
        if (want.pieBindingAbsent === true) {
          expect(config.pie).toBeUndefined();
        }
        if (want.titlePosition !== undefined) {
          expect(config.titlePosition).toBe(want.titlePosition);
        }
        assertChart280(config, want);
      });
    }
  }
});

/** The #280 expectations: scatter, histogram, stacks and the second axis. */
function assertChart280(config: ChartViewConfig, want: ChartCase['client']): void {
  if (want.xAxisColumn !== undefined) {
    expect(config.xAxis.column).toBe(want.xAxisColumn);
  }
  if (want.seriesKeyAbsent === true) {
    expect(config.seriesKey).toBeUndefined();
  }
  if (want.seriesCapAbsent === true) {
    expect(config.seriesCap).toBeUndefined();
  }
  if (want.maxPointsAbsent === true) {
    expect(config.maxPoints).toBeUndefined();
  }
  if (want.seriesCount !== undefined) {
    expect(config.series).toHaveLength(want.seriesCount);
  }
  if (want.seriesStacks !== undefined) {
    expect(config.series.map((s) => s.stack ?? null)).toEqual(want.seriesStacks);
  }
  if (want.seriesYAxes !== undefined) {
    expect(config.series.map((s) => s.yAxis)).toEqual(want.seriesYAxes);
  }
  if (want.yAxesAbsent === true) {
    expect(config.yAxes).toBeUndefined();
  }
  if (want.yAxesLeftName !== undefined) {
    expect(config.yAxes?.left?.name).toBe(want.yAxesLeftName);
  }
  if (want.yAxesLeftNameAbsent === true) {
    expect(config.yAxes?.left?.name).toBeUndefined();
  }
  if (want.yAxesRightName !== undefined) {
    expect(config.yAxes?.right?.name).toBe(want.yAxesRightName);
  }
  if (want.scatterLabel !== undefined) {
    expect(config.scatter?.label).toBe(want.scatterLabel);
  }
  if (want.scatterLabelAbsent === true) {
    expect(config.scatter).toBeDefined();
    expect(config.scatter?.label).toBeUndefined();
  }
  if (want.scatterLimit !== undefined) {
    expect(config.scatter?.limit).toBe(want.scatterLimit);
  }
  if (want.scatterBindingAbsent === true) {
    expect(config.scatter).toBeUndefined();
  }
  if (want.histogramColumn !== undefined) {
    expect(config.histogram?.column).toBe(want.histogramColumn);
  }
  if (want.histogramBins !== undefined) {
    expect(config.histogram?.bins).toBe(want.histogramBins);
  }
  if (want.histogramMin !== undefined) {
    expect(config.histogram?.min).toBe(want.histogramMin);
  }
  if (want.histogramMax !== undefined) {
    expect(config.histogram?.max).toBe(want.histogramMax);
  }
  if (want.histogramRangeAbsent === true) {
    expect(config.histogram).toBeDefined();
    expect(config.histogram?.min).toBeUndefined();
    expect(config.histogram?.max).toBeUndefined();
  }
  if (want.histogramLimit !== undefined) {
    expect(config.histogram?.limit).toBe(want.histogramLimit);
  }
  if (want.histogramBindingAbsent === true) {
    expect(config.histogram).toBeUndefined();
  }
  expectHeatmap(config, want);
}

/** The #126 expectations: the heatmap binding (heatmap.md T31). */
function expectHeatmap(config: ChartViewConfig, want: ChartCase['client']): void {
  if (want.heatmapX !== undefined) {
    expect(config.heatmap?.x).toBe(want.heatmapX);
  }
  if (want.heatmapY !== undefined) {
    expect(config.heatmap?.y).toBe(want.heatmapY);
  }
  if (want.heatmapValue !== undefined) {
    expect(config.heatmap?.value).toBe(want.heatmapValue);
  }
  if (want.heatmapMin !== undefined) {
    expect(config.heatmap?.min).toBe(want.heatmapMin);
  }
  if (want.heatmapMax !== undefined) {
    expect(config.heatmap?.max).toBe(want.heatmapMax);
  }
  if (want.heatmapRangeAbsent === true) {
    expect(config.heatmap).toBeDefined();
    expect(config.heatmap?.min).toBeUndefined();
    expect(config.heatmap?.max).toBeUndefined();
  }
  if (want.heatmapLimit !== undefined) {
    expect(config.heatmap?.limit).toBe(want.heatmapLimit);
  }
  if (want.heatmapBindingAbsent === true) {
    expect(config.heatmap).toBeUndefined();
  }
  // The interpreter never sets the category kinds: chart-view derives them from SUBSCRIBED.
  expect(config.heatmap?.xKind).toBeUndefined();
  expect(config.heatmap?.yKind).toBeUndefined();
}
