import { expect, test } from '@playwright/test';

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
  await page.locator('[data-panel="panel.price-chart"]').first().click();

  // SolisChart mounts: its container + an ECharts canvas appear, with no error placeholder.
  const chart = page.locator('.sc-chart').first();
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

  await page.locator('[data-panel="panel.symbols-chart"]').first().click();

  const chart = page.locator('.sc-chart').first();
  await expect(chart).toBeVisible({ timeout: 15_000 });
  const canvas = chart.locator('canvas').first();
  await expect(canvas).toBeVisible({ timeout: 15_000 });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // It streams: per-key series register and repaint as the windowed symbols tick.
  const snapshot = (): Promise<string> =>
    canvas.evaluate((el: HTMLCanvasElement) => el.toDataURL());
  const before = await snapshot();
  await expect.poll(snapshot, { timeout: 20_000 }).not.toBe(before);
});

// M6.22 candlestick volume: a candlestick view with a `volume` column renders a dual-pane chart
// (candles on top, volume bars below). The harness uses synthetic OHLC (all = price) over the prices
// table — enough to prove the dual-grid pipeline streams end to end (real OHLC source is a follow-up).
test('opens a candlestick chart with a volume sub-pane that streams', async ({ page }) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.candle-chart"]').first().click();

  const chart = page.locator('.sc-chart').first();
  await expect(chart).toBeVisible({ timeout: 15_000 });
  const canvas = chart.locator('canvas').first();
  await expect(canvas).toBeVisible({ timeout: 15_000 });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  const snapshot = (): Promise<string> =>
    canvas.evaluate((el: HTMLCanvasElement) => el.toDataURL());
  const before = await snapshot();
  await expect.poll(snapshot, { timeout: 20_000 }).not.toBe(before);
});
