import type { Page } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// Chart panels open keep-alive (they stay mounted when hidden — charts.md visibility gating), so across
// this shared-workspace suite several `.sc-chart` panels can be mounted at once. Target the *visible*
// one (the panel just activated) rather than `.first()`.
const visibleChart = '.sc-chart:visible';

// Keep-alive chart panels persist in the shared owner-scoped workspace. Close every open panel after
// each test (and wait for the cleared layout to autosave) so these charts don't restore into — and
// destabilize the autosave timing of — later specs in the suite.
test.afterEach(async ({ page }) => {
  const shell = page.locator('.sc-app-shell');
  if ((await shell.count()) === 0) {
    return;
  }
  const before = (await shell.getAttribute('data-workspace-saved-revision')) ?? '';
  const closers = page.locator('.sc-tab-close');
  let closedAny = false;
  for (let open = await closers.count(); open > 0; open = await closers.count()) {
    await closers.first().click();
    closedAny = true;
    await expect(closers).toHaveCount(open - 1);
  }
  if (closedAny) {
    await expect(shell).not.toHaveAttribute('data-workspace-saved-revision', before, {
      timeout: 5_000,
    });
  }
});

// M6.22 slice 5 acceptance: a `chart` view mounts SolisChart end to end (metadata → interpreter →
// mountChartView → SolisChart → ECharts) and streams live from the conflated price feed. The chart
// windows a single source row, so its update-mode points render as one clean x-monotonic line.
test('opens a streaming line chart from the menu', async ({ page }) => {
  // Headroom over the 20s streaming poll + mount waits: the windowed row-0 symbol updates only
  // ~0.5×/sec from the conflated feed, so the first repaint after the baseline snapshot can lag.
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // The chart panel is published in the baseline metadata; open it from the menu/catalog.
  await openPanels(page, 'panel.price-chart');

  // SolisChart mounts: its container + an ECharts canvas appear, with no error placeholder.
  const chart = page.locator(visibleChart);
  await expect(chart).toBeVisible({ timeout: 15_000 });
  const canvas = chart.locator('canvas').first();
  await expect(canvas).toBeVisible({ timeout: 15_000 });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // The canvas has real dimensions (ECharts sized to the panel, not a 0×0 stub).
  const box = await canvas.boundingBox();
  expect(box?.width ?? 0).toBeGreaterThan(0);
  expect(box?.height ?? 0).toBeGreaterThan(0);

  // It streams: as conflated DELTAs arrive the chart repaints, so the canvas pixels change over time.
  const snapshot = (): Promise<string> =>
    canvas.evaluate((el: HTMLCanvasElement) => el.toDataURL());
  const before = await snapshot();
  await expect.poll(snapshot, { timeout: 20_000 }).not.toBe(before);
});

// M6.22 T10: a seriesKey view fans the table into one append-mode (LTTB) series per distinct key
// value. Exercises the dynamic controller end to end (5 symbols, registered at runtime as they arrive).
test('opens a seriesKey fan-out chart that streams multiple series', async ({ page }) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.symbols-chart');

  const chart = page.locator(visibleChart);
  await expect(chart).toBeVisible({ timeout: 15_000 });
  const canvas = chart.locator('canvas').first();
  await expect(canvas).toBeVisible({ timeout: 15_000 });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  const snapshot = (): Promise<string> =>
    canvas.evaluate((el: HTMLCanvasElement) => el.toDataURL());
  const before = await snapshot();
  await expect.poll(snapshot, { timeout: 20_000 }).not.toBe(before);
});

// #274 (ADR-0045 D9), ADR-0046: the candlestick is the finance pack's `finance.candlestick`, declared from
// metadata alone (type, table, bind, config). The pack is INSTALLED, as an operator installs it:
// tools/e2e-monolith.sh builds it with the SDK preset and copies its dist into webui.packs.dir, and the
// shell loads it through /packs. The panel reaches the document through the dev-only extend endpoint,
// because a bundled document never names a pack type (ADR-0046 D5). It binds the simulator's real
// `ohlc-bars` table (one row per symbol, its bar rolling over each interval), with volume, so the pack
// draws its two panes: it loads through /packs, mounts without a problem state, and paints from the feed.
const CANDLE_PANEL = {
  id: 'panel.candle-chart',
  title: 'Candle + Volume (demo)',
  view: {
    type: 'finance.candlestick',
    table: 'ohlc-bars',
    bind: {
      time: 'barStart',
      open: 'open',
      high: 'high',
      low: 'low',
      close: 'close',
      volume: 'volume',
    },
    config: { historyDepth: 500 },
  },
};

test('opens the finance pack candlestick with a volume pane that streams', async ({
  page,
  request,
}) => {
  test.setTimeout(45_000);
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [CANDLE_PANEL] },
  });
  expect(published.status(), await published.text()).toBe(200);
  try {
    await openCandle(page);
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
});

async function openCandle(page: Page): Promise<void> {
  const bundle = page.waitForResponse((r) => /\/packs\/finance\/finance-[^/]+\.js$/.test(r.url()));
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.candle-chart');
  const response = await bundle;
  expect(response.headers()['content-type']).toContain('text/javascript');

  const view = page.locator('.sc-pack-view:visible');
  await expect(view).toBeVisible({ timeout: 15_000 });
  const canvas = view.locator('canvas').first();
  await expect(canvas).toBeVisible({ timeout: 15_000 });
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);

  // The pack counts its paints: more than one means the live feed reached it, not just the mount.
  const paints = async (): Promise<number> =>
    Number((await view.getAttribute('data-sc-paints')) ?? '0');
  await expect.poll(paints, { timeout: 20_000 }).toBeGreaterThan(1);
  const snapshot = (): Promise<string> =>
    canvas.evaluate((el: HTMLCanvasElement) => el.toDataURL());
  const before = await snapshot();
  await expect.poll(snapshot, { timeout: 20_000 }).not.toBe(before);
}

// M6.22 panel-visibility gating: a keep-alive chart stays mounted but stops painting while its panel is
// hidden (its `data-sc-paints` flush counter freezes), then catches up on re-show.
test('pauses painting while its panel is hidden and catches up on re-show', async ({ page }) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.price-chart');
  await expect(page.locator(visibleChart)).toBeVisible({ timeout: 15_000 });
  // A stable handle to THIS chart element — keep-alive keeps it mounted across hide/show, so the handle
  // stays valid (and readable) even while the panel is hidden.
  const chart = await page.locator(visibleChart).elementHandle();
  if (chart === null) {
    throw new Error('expected a visible chart');
  }
  const paints = async (): Promise<number> =>
    Number((await chart.getAttribute('data-sc-paints')) ?? '0');
  await expect.poll(paints, { timeout: 20_000 }).toBeGreaterThan(1);

  // Open the prices grid as a second tab in the same group → the chart's panel hides (stays mounted).
  await openPanels(page, 'panel.prices');
  const gridBody = page.locator('.sc-grid-body').first();
  await expect(gridBody).toBeVisible({ timeout: 10_000 });
  await expect.poll(() => chart.isVisible()).toBe(false);

  // While hidden the chart's paint counter freezes — even though deltas keep flowing (the now-visible
  // grid keeps updating over the same window), proving the freeze is the gate, not a stalled feed.
  const whileHidden = await paints();
  const gridBefore = await gridBody.textContent();
  await page.waitForTimeout(3000);
  expect(await paints()).toBe(whileHidden);
  await expect.poll(() => gridBody.textContent()).not.toBe(gridBefore);

  // Re-activate the chart panel → it catches up and resumes painting (no remount: same element).
  await openPanels(page, 'panel.price-chart');
  await expect.poll(() => chart.isVisible()).toBe(true);
  await expect.poll(paints, { timeout: 20_000 }).toBeGreaterThan(whileHidden);
});

// #111 guards, driven through the __SC_CHART_DEBUG seam (the canvas renderer is a black box —
// the prior specs only asserted "canvas repaints", which a 1000×-off, all-hidden chart passes).
test('chart x values are sane epoch millis and a legend toggle survives a reload (#111)', async ({
  page,
}) => {
  await page.addInitScript(() => {
    (globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.symbols-chart');
  await expect(page.locator('.sc-chart').first()).toBeVisible({ timeout: 15_000 });

  const readOption = () =>
    page.evaluate(() => {
      const el = [...document.querySelectorAll('.sc-chart, .sc-chart *')].find(
        (d) => (d as { __scChart?: unknown }).__scChart !== undefined
      ) as { __scChart?: { getOption(): unknown } } | undefined;
      const o = el?.__scChart?.getOption() as
        | {
            series?: { name?: string; data?: [number, number][] }[];
            legend?: { selected?: Record<string, boolean> }[];
          }
        | undefined;
      return o === undefined
        ? undefined
        : {
            series: (o.series ?? []).map((s) => ({
              name: s.name,
              points: s.data?.length ?? 0,
              lastX: s.data?.[s.data.length - 1]?.[0],
            })),
            selected: o.legend?.[0]?.selected,
          };
    });

  // Points accrue with x in SANE epoch millis — within an hour of now (the micros bug put them
  // ~55,000 years out; clock skew and conflation lag stay well inside an hour).
  await expect
    .poll(async () => (await readOption())?.series.some((s) => s.points > 0) ?? false, {
      timeout: 20_000,
    })
    .toBe(true);
  const before = await readOption();
  const lastX = before?.series.find((s) => s.points > 0)?.lastX ?? 0;
  expect(Math.abs(Date.now() - lastX)).toBeLessThan(60 * 60 * 1000);

  // Toggle the first series off via the public action API (the canvas legend has no DOM), then
  // reload: the hidden state must survive through the persisted workspace (hidden-list, #111).
  const name = before?.series[0]?.name ?? '';
  expect(name).not.toBe('');
  await page.evaluate((seriesName) => {
    const el = [...document.querySelectorAll('.sc-chart, .sc-chart *')].find(
      (d) => (d as { __scChart?: unknown }).__scChart !== undefined
    ) as { __scChart?: { dispatchAction(a: { type: string; name: string }): void } } | undefined;
    el?.__scChart?.dispatchAction({ type: 'legendToggleSelect', name: seriesName });
  }, name);
  // Let the debounced view-state save flush before reloading.
  await page.waitForTimeout(1200);

  await page.reload();
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect(page.locator('.sc-chart').first()).toBeVisible({ timeout: 15_000 });
  await expect
    .poll(async () => (await readOption())?.selected?.[name], { timeout: 20_000 })
    .toBe(false);
});
