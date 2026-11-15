import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// #126 acceptance: the CPU Heatmap panel draws `cpu-history` as a matrix (heatmap.md T31) — one cell
// per core per sweep, x the sweep time, y the core — through the x-descending row window, declared in
// metadata alone. Only host-independent facts are asserted (heatmap.md §Consumers): the window's
// width in sweeps and whether the T30 note shows both depend on the host's core count.

const PANEL = 'panel.cpu-heatmap';

interface HeatmapSnapshot {
  xLabels: string[];
  yLabels: string[];
  cells: { name: string; value: number[] }[];
  visualMap: { min?: number; max?: number; dimension?: number } | undefined;
  /** `typeof` the tooltip formatter: a function, which `page.evaluate` cannot carry across itself. */
  tooltip: string;
}

/** The heatmap's option, read through the __SC_CHART_DEBUG seam, or undefined until it mounts. */
async function readHeatmap(page: Page): Promise<HeatmapSnapshot | undefined> {
  return page.evaluate((panel) => {
    const root = document.querySelector(`[data-sc-panel="${panel}"]`);
    if (!root) {
      return undefined;
    }
    const el = [...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
      (d) => (d as { __scChart?: unknown }).__scChart !== undefined
    ) as { __scChart?: { getOption(): unknown } } | undefined;
    const o = el?.__scChart?.getOption() as
      | {
          series?: { type?: string; data?: unknown[] }[];
          xAxis?: { data?: unknown[] }[];
          yAxis?: { data?: unknown[] }[];
          visualMap?: { min?: number; max?: number; dimension?: number }[];
          tooltip?: { formatter?: unknown }[];
        }
      | undefined;
    const s = o?.series?.[0];
    if (!s || s.type !== 'heatmap') {
      return undefined;
    }
    return {
      xLabels: (o.xAxis?.[0]?.data ?? []).map(String),
      yLabels: (o.yAxis?.[0]?.data ?? []).map(String),
      cells: (s.data ?? []) as { name: string; value: number[] }[],
      visualMap: o.visualMap?.[0],
      tooltip: typeof o.tooltip?.[0]?.formatter,
    };
  }, PANEL);
}

/**
 * Show the first cell's tooltip and read what ECharts rendered (`showDelay` is 0). The option read
 * can be a frame ahead of the cell shown: the flush's `setOption(…, { lazyUpdate: true })` merges the
 * option at once and installs the data on the next frame, so the caller polls for agreement. The
 * tooltip is the chart element's child that holds no canvas; its arrow carries no text.
 */
async function showFirstCellTip(page: Page): Promise<{ name: string; shown: string } | undefined> {
  return page.evaluate((panel) => {
    const root = document.querySelector(`[data-sc-panel="${panel}"]`);
    type ChartElement = Element & {
      __scChart?: {
        getOption(): unknown;
        dispatchAction(a: { type: string; seriesIndex: number; dataIndex: number }): void;
      };
    };
    const el = [...(root?.querySelectorAll<ChartElement>('.sc-chart, .sc-chart *') ?? [])].find(
      (d) => d.__scChart !== undefined
    );
    const chart = el?.__scChart;
    const o = chart?.getOption() as { series?: { data?: { name?: string }[] }[] } | undefined;
    const name = o?.series?.[0]?.data?.[0]?.name;
    if (!el || !chart || name === undefined) {
      return undefined;
    }
    chart.dispatchAction({ type: 'showTip', seriesIndex: 0, dataIndex: 0 });
    const tip = [...el.children].find((c) => c.querySelector('canvas') === null);
    return { name, shown: tip?.textContent ?? '' };
  }, PANEL);
}

test('the CPU heatmap draws one cell per core per sweep, newest sweeps kept', async ({ page }) => {
  await page.addInitScript(() => {
    (globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  // Not in the first-run layout (the Chart Types panel's reason), so open it the way a user does.
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator(`[data-panel="${PANEL}"]`).click();
  await expect(
    page.locator('.sc-panel-tab').filter({ has: page.getByText('CPU Heatmap', { exact: true }) })
  ).toBeVisible({ timeout: 15_000 });
  await expect(page.locator(`[data-sc-panel="${PANEL}"] .sc-chart canvas`).first()).toBeVisible({
    timeout: 15_000,
  });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // At least two sweeps, so the matrix has more than one column.
  await expect
    .poll(async () => (await readHeatmap(page))?.xLabels.length ?? 0, { timeout: 30_000 })
    .toBeGreaterThan(1);
  const map = (await readHeatmap(page)) as HeatmapSnapshot;

  // y: the sampler's cores plus their total, in the numeric-collator order.
  expect(map.yLabels).toContain('total');
  expect(map.yLabels.some((label) => /^cpu\d+$/.test(label))).toBe(true);
  expect(map.yLabels.at(-1)).toBe('total');
  // x: timestamp categories labelled as times of day (one local day of history), ascending.
  for (const label of map.xLabels) {
    expect(label).toMatch(/\d{1,2}:\d{2}:\d{2}/);
  }

  // Every cell sits on the axes, its colour value inside the fixed 0..100 scale, its raw value finite.
  expect(map.cells.length).toBeGreaterThan(0);
  for (const cell of map.cells) {
    const [xi = -1, yi = -1, colour = NaN, raw = NaN] = cell.value;
    expect(xi).toBeGreaterThanOrEqual(0);
    expect(xi).toBeLessThan(map.xLabels.length);
    expect(yi).toBeGreaterThanOrEqual(0);
    expect(yi).toBeLessThan(map.yLabels.length);
    expect(colour).toBeGreaterThanOrEqual(0);
    expect(colour).toBeLessThanOrEqual(100);
    expect(Number.isFinite(raw)).toBe(true);
    expect(cell.name).toContain(' · ');
  }
  // One sweep stamps every core with one sampleTime, so a column is a whole sweep: some column holds a
  // cell per core. (Not necessarily the newest — a sweep can be mid-delivery — nor the oldest, which the
  // window may cut, heatmap.md T31.)
  const perColumn = new Map<number, number>();
  for (const cell of map.cells) {
    const x = cell.value[0] ?? -1;
    perColumn.set(x, (perColumn.get(x) ?? 0) + 1);
  }
  expect(Math.max(...perColumn.values())).toBe(map.yLabels.length);

  // The colour key, on the colour dimension, with the fixed scale.
  expect(map.visualMap).toMatchObject({ min: 0, max: 100, dimension: 2 });
  // The tooltip, a function formatter that HTML-encodes the cell's name (#349): rendered by ECharts
  // into the page, it reads back as exactly that name.
  expect(map.tooltip).toBe('function');
  await expect
    .poll(
      async () => {
        const tip = await showFirstCellTip(page);
        return tip !== undefined && tip.name.includes(' · ') && tip.shown === tip.name;
      },
      { timeout: 10_000 }
    )
    .toBe(true);
});
