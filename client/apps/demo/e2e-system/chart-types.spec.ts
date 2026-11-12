import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// #280 acceptance: the Chart Types panel's four views, end to end against the live monolith —
// a stacked area (T26), a second y axis (T27), a scatter (T28) and a histogram (T29), all declared in
// metadata alone. Assertions read each view's ECharts option through the __SC_CHART_DEBUG seam.

const PANEL = 'panel.chart-types';

interface OptionSnapshot {
  series: {
    id?: string;
    name?: string;
    type?: string;
    stack?: string;
    step?: string;
    yAxisIndex?: number;
    data?: unknown[];
  }[];
  yAxis: { name?: string; scale?: boolean; position?: string }[];
  xAxis: { type?: string; data?: unknown[] }[];
  tooltip: { trigger?: string }[];
}

/** One view's chart option, or undefined until it has mounted. */
async function readOption(page: Page, view: string): Promise<OptionSnapshot | undefined> {
  return page.evaluate(
    ({ panel, viewId }) => {
      const root = document.querySelector(
        `[data-sc-panel="${panel}"] .sc-panel-view[data-view="${viewId}"]`
      );
      if (!root) {
        return undefined;
      }
      const el = [...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
        (d) => (d as { __scChart?: unknown }).__scChart !== undefined
      ) as { __scChart?: { getOption(): unknown } } | undefined;
      return el?.__scChart?.getOption() as OptionSnapshot | undefined;
    },
    { panel: PANEL, viewId: view }
  );
}

async function boot(page: Page): Promise<void> {
  await page.addInitScript(() => {
    (globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  // Not in the first-run layout (a sixth default tab would change the layout every other suite
  // asserts), so open it the way a user does.
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator(`[data-panel="${PANEL}"]`).click();
  const tab = page
    .locator('.sc-panel-tab')
    .filter({ has: page.getByText('Chart Types', { exact: true }) });
  await expect(tab).toBeVisible({ timeout: 15_000 });
  await expect(page.locator(`[data-sc-panel="${PANEL}"] .sc-chart canvas`).first()).toBeVisible({
    timeout: 15_000,
  });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
}

test('the stacked memory area aligns both pools on one x grid and draws held values', async ({
  page,
}) => {
  await boot(page);
  await expect
    .poll(
      async () => {
        const series = (await readOption(page, 'memory-stacked'))?.series ?? [];
        return series.filter((s) => (s.data?.length ?? 0) > 1).length;
      },
      { timeout: 30_000 }
    )
    .toBe(2);
  const series = (await readOption(page, 'memory-stacked'))?.series ?? [];
  for (const s of series) {
    expect(s.stack).toBe('left:used');
    expect(s.step).toBe('end');
  }
  // The point of T26: ECharts stacks by POSITION on a time axis, so the members must carry identical
  // x sequences. Compare them element for element.
  const xs = series.map((s) => (s.data as [number, number | null][]).map(([x]) => x));
  expect(xs[0]).toEqual(xs[1]);
  // An axis carrying a stack includes zero.
  expect((await readOption(page, 'memory-stacked'))?.yAxis[0]?.scale).toBe(false);
});

test('the dual-axis memory chart puts percent on a named right axis', async ({ page }) => {
  await boot(page);
  await expect
    .poll(async () => (await readOption(page, 'memory-dual'))?.yAxis.length ?? 0, {
      timeout: 30_000,
    })
    .toBe(2);
  const option = await readOption(page, 'memory-dual');
  expect(option?.yAxis.map((a) => a.name)).toEqual(['Bytes', '%']);
  expect(option?.yAxis[1]?.position).toBe('right');
  await expect
    .poll(
      async () =>
        ((await readOption(page, 'memory-dual'))?.series ?? [])
          .filter((s) => s.yAxisIndex === 1)
          .map((s) => s.name ?? '')
          .sort(),
      { timeout: 30_000 }
    )
    .toEqual(['physical used %', 'swap used %']);
});

test('the process scatter draws one labelled point per process with an item tooltip', async ({
  page,
}) => {
  await boot(page);
  await expect
    .poll(async () => (await readOption(page, 'process-scatter'))?.series[0]?.data?.length ?? 0, {
      timeout: 30_000,
    })
    .toBeGreaterThan(1);
  const option = await readOption(page, 'process-scatter');
  expect(option?.series[0]?.type).toBe('scatter');
  expect(option?.tooltip[0]?.trigger).toBe('item');
  const points = (option?.series[0]?.data ?? []) as { value: [number, number]; name?: string }[];
  for (const point of points) {
    expect(Number.isFinite(point.value[0])).toBe(true);
    expect(Number.isFinite(point.value[1])).toBe(true);
  }
  expect(points.some((p) => (p.name ?? '').length > 0)).toBe(true);
});

test('the resident-memory histogram counts processes into 32 fixed bins', async ({ page }) => {
  await boot(page);
  await expect
    .poll(
      async () => {
        const data = ((await readOption(page, 'rss-histogram'))?.series[0]?.data ?? []) as {
          value: number;
        }[];
        return data.reduce((sum, d) => sum + d.value, 0);
      },
      { timeout: 30_000 }
    )
    .toBeGreaterThan(0);
  const option = await readOption(page, 'rss-histogram');
  expect(option?.xAxis[0]?.type).toBe('category');
  expect(option?.xAxis[0]?.data).toHaveLength(32);
  expect(option?.series[0]?.data).toHaveLength(32);
  // A process above 1 GiB is not counted and is reported in the note; whether this host has one is
  // not ours to assume, so the note is checked for its wording only when it shows.
  const note = page.locator(`[data-sc-panel="${PANEL}"] .sc-chart-row-note`);
  if ((await note.count()) > 0) {
    await expect(note.first()).toHaveText(/(rows|not counted)/);
  }
});
