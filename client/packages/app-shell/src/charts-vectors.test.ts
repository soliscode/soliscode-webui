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
      });
    }
  }
});
