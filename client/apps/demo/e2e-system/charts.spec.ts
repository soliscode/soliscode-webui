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
/**
 * Block until the SERVER has accrued more than the widest offered range (65s), so the assertions
 * below are about clipping rather than about a chart that has not filled yet.
 *
 * The cpu panel is used as the clock because a chart reports only what its window admits — a ranged
 * one can never say "more than a minute has passed". It used to be the clock by accident: it was the
 * one panel with no declared `range`, so it accrued everything. #161 gave it a default (an unranged
 * live chart looks frozen), so the barrier now SELECTS All explicitly. Same intent, no longer resting
 * on an incidental property of the demo document.
 */
async function awaitMoreThanAMinuteOfHistory(page: Page): Promise<void> {
  const cpu = page.locator('[data-sc-panel="panel.cpu"]');
  await cpu.locator('.sc-chart-range [data-sc-range="all"]').click();
  await expect
    .poll(
      async () => {
        const s = (await readSeries(page, 'panel.cpu'))?.find((x) => x.name === 'total');
        return s === undefined ? 0 : s.lastX - s.firstX;
      },
      { timeout: 150_000, intervals: [2_000] }
    )
    .toBeGreaterThan(65_000);
}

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

  // Precondition: the server has accrued more than the memory panel's declared minute.
  await awaitMoreThanAMinuteOfHistory(page);

  // The memory panel saw at least as much (a 2-pool backfill reaches further back than a 13-core
  // one) and is nonetheless clipped to its declared range.
  expect(await spanOf('panel.memory', 'physical')).toBeLessThanOrEqual(65_000);
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
});

// #137 T24 acceptance: the memory panel offers 30s/1m/5m plus All, and CHOOSING one re-clips the
// chart. Driven through the real control — a unit test can assert the callback fires, but only this
// proves the click reaches the chart's data plane and the canvas re-renders on the new window.
test('the range control re-clips the chart, and All restores the full retained series', async ({
  page,
}) => {
  test.setTimeout(180_000);
  await boot(page);
  const memory = page.locator('[data-sc-panel="panel.memory"]');
  await expect(memory.locator('.sc-chart canvas').first()).toBeVisible({ timeout: 15_000 });

  const spanOf = async (panel: string, series: string): Promise<number> => {
    const s = (await readSeries(page, panel))?.find((x) => x.name === series);
    return s === undefined ? 0 : s.lastX - s.firstX;
  };

  // The declared default is 1m, so that is the entry that opens selected.
  const group = memory.locator('.sc-chart-range');
  // A SINGLE-view panel declares no view title and gets no region label (both are the multi-view
  // captioning mechanism, #131), so the group falls back to the generic name. A view that declares
  // one — where disambiguation actually matters — is named after it.
  await expect(group).toHaveAttribute('aria-label', 'Chart range');
  await expect(group.locator('[data-sc-range="60000"]')).toHaveAttribute('aria-checked', 'true');

  // Wait until there is more history than the widest offered range, so every step below is a real
  // clip rather than "there isn't much data yet".
  await awaitMoreThanAMinuteOfHistory(page);

  await group.locator('[data-sc-range="30000"]').click();
  await expect
    .poll(async () => spanOf('panel.memory', 'physical'), { timeout: 15_000 })
    .toBeLessThanOrEqual(35_000);

  // All removes the range entirely: the chart goes back to everything it retains, which is more
  // than any offered window.
  await group.locator('[data-sc-range="all"]').click();
  await expect(group.locator('[data-sc-range="all"]')).toHaveAttribute('aria-checked', 'true');
  await expect
    .poll(async () => spanOf('panel.memory', 'physical'), { timeout: 15_000 })
    .toBeGreaterThan(65_000);

  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
});

// #137 T25 acceptance: the window is in the SUBSCRIPTION, so widening the range fetches more history
// rather than merely un-clipping what the client happened to hold. The memory panel opens at its
// declared 1m — which is now also all it ASKED the server for — so the only way its span can exceed
// a minute is a re-read with a wider window.
test('widening the range re-reads history from the server, not just the client buffer', async ({
  page,
}) => {
  test.setTimeout(180_000);
  await boot(page);
  const memory = page.locator('[data-sc-panel="panel.memory"]');
  await expect(memory.locator('.sc-chart canvas').first()).toBeVisible({ timeout: 15_000 });

  const spanOf = async (panel: string, series: string): Promise<number> => {
    const s = (await readSeries(page, panel))?.find((x) => x.name === series);
    return s === undefined ? 0 : s.lastX - s.firstX;
  };

  // Precondition: the server holds more than a minute, so a wider window has something to return.
  await awaitMoreThanAMinuteOfHistory(page);

  // At the declared 1m default the chart holds only a minute — it never asked for more.
  expect(await spanOf('panel.memory', 'physical')).toBeLessThanOrEqual(65_000);

  await memory.locator('.sc-chart-range [data-sc-range="300000"]').click();

  // Beyond a minute: those points were not in the client's buffer a moment ago.
  await expect
    .poll(async () => spanOf('panel.memory', 'physical'), { timeout: 30_000 })
    .toBeGreaterThan(65_000);
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);
});
