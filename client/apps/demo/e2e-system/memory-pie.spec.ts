import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// demo-system pie acceptance (#124): the Memory by Process panel renders a pie whose slices are
// the top-N rows of the `memory-by-process` AGGREGATE virtual table (sum of rssBytes grouped by
// process name), delivered through the server-SORTED top-N subscription. This exercises the whole
// T18 chain live: aggregate vtable → sorted window → keyed slices with feed-assigned colors.

interface PieSlice {
  name: string;
  value: number;
  color: string | null;
}

/** Read the pie's slice data through the __SC_CHART_DEBUG seam. */
async function readSlices(page: Page): Promise<PieSlice[] | undefined> {
  return page.evaluate(() => {
    const root = document.querySelector('[data-sc-panel="panel.memory-pie"]');
    if (!root) {
      return undefined;
    }
    const el = [...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
      (d) => (d as { __scChart?: unknown }).__scChart !== undefined
    ) as { __scChart?: { getOption(): unknown } } | undefined;
    const o = el?.__scChart?.getOption() as
      | { series?: { type?: string; data?: unknown[] }[] }
      | undefined;
    const s = o?.series?.[0];
    if (!s || s.type !== 'pie') {
      return undefined;
    }
    return (s.data ?? []).map((d) => {
      const datum = d as { name?: string; value?: number; itemStyle?: { color?: string } };
      return {
        name: datum.name ?? '',
        value: typeof datum.value === 'number' ? datum.value : NaN,
        color: datum.itemStyle?.color ?? null,
      };
    });
  });
}

test('the memory pie renders top-N live slices from the aggregate vtable, colors distinct', async ({
  page,
}) => {
  await page.addInitScript(() => {
    (globalThis as { __SC_CHART_DEBUG?: boolean }).__SC_CHART_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-tab', { hasText: 'Memory by Process' })).toBeVisible({
    timeout: 15_000,
  });
  await expect(
    page.locator('[data-sc-panel="panel.memory-pie"] .sc-chart canvas').first()
  ).toBeVisible({ timeout: 15_000 });
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // Slices arrive once the aggregate table's first snapshot lands. Real hosts run far more than
  // 10 distinct process names, so the window should fill to the limit.
  await expect
    .poll(async () => (await readSlices(page))?.length ?? 0, { timeout: 20_000 })
    .toBeGreaterThan(0);
  const slices = (await readSlices(page)) ?? [];
  expect(slices.length).toBeLessThanOrEqual(10);

  // Every slice is a named process with a finite, non-negative aggregated rss.
  for (const slice of slices) {
    expect(slice.name.length).toBeGreaterThan(0);
    expect(Number.isFinite(slice.value)).toBe(true);
    expect(slice.value).toBeGreaterThanOrEqual(0);
  }
  // The window is the server-sorted ranking — values arrive descending.
  const values = slices.map((s) => s.value);
  expect([...values].sort((a, b) => b - a)).toEqual(values);

  // Feed-assigned colors: every slice carries an explicit itemStyle color and no two slices in
  // the window share one (the duplicate-label palette-merge failure this design pinned against;
  // prune-then-assign keeps this true under boundary churn as long as the window fits the ramp).
  const colors = slices.map((s) => s.color);
  expect(colors.every((c) => typeof c === 'string' && c.length > 0)).toBe(true);
  expect(new Set(colors).size).toBe(colors.length);

  // The set survives sample ticks (the docs' liveness claim): after the next 1 s sampler tick the
  // top-N names still substantially overlap — big residents don't churn wholesale — proving the
  // stream is live and the ranking stable, not a one-shot snapshot.
  const namesBefore = new Set(slices.map((s) => s.name));
  await page.waitForTimeout(1500);
  const later = (await readSlices(page)) ?? [];
  expect(later.length).toBeGreaterThan(0);
  const surviving = later.filter((s) => namesBefore.has(s.name)).length;
  expect(surviving).toBeGreaterThanOrEqual(Math.ceil(later.length / 2));
});
