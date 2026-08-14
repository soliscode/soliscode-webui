import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// demo-system slice-2 acceptance (#115): the cpu/memory chart panels, end-to-end against the live
// monolith — the framework's chart bindings (seriesKey fan-out, time x-axis) over the OSHI cpu and
// memory tables. Assertions read the ECharts option through the __SC_CHART_DEBUG seam (the canvas
// is a black box), scoped per panel because two charts are open at once.

interface SeriesSnapshot {
  name: string;
  points: number;
  firstX: number;
  lastX: number;
}

/** Read one panel's chart option (series names + point counts) through the debug seam. */
async function readSeries(page: Page, panelId: string): Promise<SeriesSnapshot[] | undefined> {
  return page.evaluate((panel) => {
    const root = document.querySelector(`[data-sc-panel="${panel}"]`);
    if (!root) {
      return undefined;
    }
    const el = [...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
      (d) => (d as { __scChart?: unknown }).__scChart !== undefined
    ) as { __scChart?: { getOption(): unknown } } | undefined;
    const o = el?.__scChart?.getOption() as
      | { series?: { name?: string; data?: [number, number][] }[] }
      | undefined;
    return o === undefined
      ? undefined
      : (o.series ?? []).map((s) => ({
          name: s.name ?? '',
          points: s.data?.length ?? 0,
          firstX: s.data?.[0]?.[0] ?? 0,
          lastX: s.data?.[s.data.length - 1]?.[0] ?? 0,
        }));
  }, panelId);
}

/** Boot with the debug seam on; the slice-2 first-run default opens all three panels. */
async function boot(page: Page): Promise<void> {
  await page.addInitScript(() => {
    (globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  for (const title of ['Processes', 'CPU', 'Memory']) {
    // Exact title match — plain hasText is a substring filter, and 'Memory' would also hit the
    // 'Memory by Process' pie tab (#124).
    await expect(
      page.locator('.sc-panel-tab').filter({ has: page.getByText(title, { exact: true }) })
    ).toBeVisible({ timeout: 15_000 });
  }
}

test('the cpu chart fans out per-core series including total, and points accrue', async ({
  page,
}) => {
  await boot(page);
  await expect(page.locator('[data-sc-panel="panel.cpu"] .sc-chart canvas').first()).toBeVisible({
    timeout: 15_000,
  });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // Series fan out from the `core` key: `total` plus at least one per-core series.
  await expect
    .poll(async () => (await readSeries(page, 'panel.cpu'))?.map((s) => s.name) ?? [], {
      timeout: 20_000,
    })
    .toEqual(expect.arrayContaining(['total', 'cpu0']));

  // Points accrue across sample ticks (the per-sweep sampleTime patch advances x).
  await expect
    .poll(
      async () =>
        (await readSeries(page, 'panel.cpu'))?.find((s) => s.name === 'total')?.points ?? 0,
      { timeout: 20_000 }
    )
    .toBeGreaterThan(1);

  // x values are sane epoch millis (the timestamp-micros carrier converts correctly).
  const total = (await readSeries(page, 'panel.cpu'))?.find((s) => s.name === 'total');
  expect(Math.abs(Date.now() - (total?.lastX ?? 0))).toBeLessThan(60 * 60 * 1000);
});

test('the memory chart streams both pools', async ({ page }) => {
  await boot(page);
  await expect(page.locator('[data-sc-panel="panel.memory"] .sc-chart canvas').first()).toBeVisible(
    { timeout: 15_000 }
  );
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  await expect
    .poll(async () => (await readSeries(page, 'panel.memory'))?.map((s) => s.name).sort() ?? [], {
      timeout: 20_000,
    })
    .toEqual(['physical', 'swap']);

  await expect
    .poll(
      async () =>
        (await readSeries(page, 'panel.memory'))?.find((s) => s.name === 'physical')?.points ?? 0,
      { timeout: 20_000 }
    )
    .toBeGreaterThan(1);
});

// #136 slice 4-2 acceptance: the chart opens showing its PAST. Before the backfill, a freshly-opened
// cpu panel started empty and accrued one point per second, so its x-span was however long you had
// been watching. Now it is seeded from `cpu-history` — a one-shot read of the history table the
// derived `cpu` is `last()` of — so the span covers the server's retained window immediately.
test('the cpu chart opens seeded with history, not accruing from empty', async ({ page }) => {
  const opened = Date.now();
  await boot(page);
  await expect(page.locator('[data-sc-panel="panel.cpu"] .sc-chart canvas').first()).toBeVisible({
    timeout: 15_000,
  });

  // The differential that makes this a real assertion: a chart accruing live can only ever span the
  // time since IT opened. Poll for the seed to land, then check the span against that elapsed time.
  const spanMs = async (): Promise<number> => {
    const total = (await readSeries(page, 'panel.cpu'))?.find((s) => s.name === 'total');
    return total === undefined ? 0 : total.lastX - total.firstX;
  };
  await expect.poll(spanMs, { timeout: 20_000 }).toBeGreaterThan(10_000);

  // Seeded, not merely long-running: the span exceeds the wall time this panel has been open. (The
  // backfill is bounded by the server's viewport cap, so this is a floor, not the full window.)
  expect(await spanMs()).toBeGreaterThan(Date.now() - opened);
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
});

// #137 T22 acceptance: the memory panel declares `xAxis.range: "1m"`, so it shows only the last
// minute however much history it has; the cpu panel beside it declares none and shows everything.
//
// The differential needs the server to actually HAVE more than a minute of history, which it does
// not the instant the suite starts — so this waits for that precondition on the UNRANGED panel
// rather than assuming it. Without the wait the clip assertion passes vacuously (nothing to clip
// yet), which is what the first version of this test did.
test('a declared x-axis range clips the chart to its trailing window', async ({ page }) => {
  test.setTimeout(180_000);
  await boot(page);
  await expect(page.locator('[data-sc-panel="panel.memory"] .sc-chart canvas').first()).toBeVisible(
    { timeout: 15_000 }
  );

  const spanOf = async (panel: string, series: string): Promise<number> => {
    const s = (await readSeries(page, panel))?.find((x) => x.name === series);
    return s === undefined ? 0 : s.lastX - s.firstX;
  };

  // Precondition: the un-ranged cpu panel has accrued more than the memory panel's declared minute.
  await expect
    .poll(async () => spanOf('panel.cpu', 'total'), { timeout: 150_000, intervals: [2_000] })
    .toBeGreaterThan(65_000);

  // The memory panel saw at least as much (a 2-pool backfill reaches further back than a 13-core
  // one) and is nonetheless clipped to its declared range.
  expect(await spanOf('panel.memory', 'physical')).toBeLessThanOrEqual(65_000);
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
});
