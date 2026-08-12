import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// demo-system gauge acceptance (#123): the System Gauges panel — the demo's FIRST multi-view
// panel — renders two gauge dials (cpu total %, memory used %) over the server-filtered one-row
// subscriptions. Assertions read the ECharts option through the __SC_CHART_DEBUG seam, scoped
// PER VIEW (.sc-panel-view[data-view=…]) — the first-chart-under-panel helper would read the
// wrong view here.

interface GaugeState {
  type: string;
  min: number;
  max: number;
  value: number | null;
}

/** Read one gauge view's series state through the debug seam. */
async function readGauge(page: Page, viewId: string): Promise<GaugeState | undefined> {
  return page.evaluate((view) => {
    const root = document.querySelector(
      `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${view}"]`
    );
    if (!root) {
      return undefined;
    }
    const el = [...root.querySelectorAll('.sc-chart, .sc-chart *')].find(
      (d) => (d as { __scChart?: unknown }).__scChart !== undefined
    ) as { __scChart?: { getOption(): unknown } } | undefined;
    const o = el?.__scChart?.getOption() as
      | { series?: { type?: string; min?: number; max?: number; data?: unknown[] }[] }
      | undefined;
    const s = o?.series?.[0];
    if (!s) {
      return undefined;
    }
    const datum = s.data?.[0];
    const value =
      typeof datum === 'number'
        ? datum
        : ((datum as { value?: number } | undefined)?.value ?? null);
    return {
      type: s.type ?? '',
      min: s.min ?? -1,
      max: s.max ?? -1,
      value: typeof value === 'number' && Number.isFinite(value) ? value : null,
    };
  }, viewId);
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
  await expect(page.locator('.sc-panel-tab', { hasText: 'System Gauges' })).toBeVisible({
    timeout: 15_000,
  });
}

// #131 acceptance: the panel's two regions are NAMED. Before this, the panel rendered two
// identical unlabelled dials — the metadata declared "CPU"/"Memory" all along and the shell
// never drew them.
test('each gauge region is captioned with its declared view title and labelled for a11y', async ({
  page,
}) => {
  await boot(page);

  const regions: [string, string][] = [
    ['gauge-cpu', 'CPU'],
    ['gauge-memory', 'Memory'],
  ];
  for (const [viewId, title] of regions) {
    const leaf = page.locator(
      `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${viewId}"]`
    );
    const caption = leaf.locator('.sc-view-caption');
    await expect(caption).toHaveText(title, { timeout: 15_000 });
    // The region is announced by that name (never a bare unlabelled group).
    await expect(leaf).toHaveAttribute('role', 'group');
    const captionId = await caption.getAttribute('id');
    expect(captionId).toBe(`sc-view-caption:panel.gauges/${viewId}`);
    await expect(leaf).toHaveAttribute('aria-labelledby', captionId ?? '');
  }
});

test('both gauge dials render and receive live values via the filtered one-row subscribe', async ({
  page,
}) => {
  await boot(page);

  for (const viewId of ['gauge-cpu', 'gauge-memory']) {
    await expect(
      page
        .locator(
          `[data-sc-panel="panel.gauges"] .sc-panel-view[data-view="${viewId}"] .sc-chart canvas`
        )
        .first()
    ).toBeVisible({ timeout: 15_000 });
  }
  await expect(page.locator('.sc-chart-error')).toHaveCount(0);

  // Each dial is a gauge series with the declared bounds, and — the #123 blocker's regression
  // guard — the FILTERED subscription delivers the BOUND row's value (cpu 'total' sorts LAST in
  // key order, so an unfiltered window would leave this dial awaiting forever).
  for (const viewId of ['gauge-cpu', 'gauge-memory']) {
    await expect
      .poll(async () => (await readGauge(page, viewId))?.value, { timeout: 20_000 })
      .not.toBeNull();
    const state = await readGauge(page, viewId);
    expect(state?.type).toBe('gauge');
    expect(state?.min).toBe(0);
    expect(state?.max).toBe(100);
    expect(state?.value).toBeGreaterThanOrEqual(0);
    expect(state?.value).toBeLessThanOrEqual(100);
  }
});
