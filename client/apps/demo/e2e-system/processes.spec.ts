import { expect, test, type Page } from '@playwright/test';

// demo-system slice-1 acceptance (#114): the processes panel, end-to-end against the live monolith
// under the `demo-system` profile — the framework rendering demo-system.json with the OSHI source
// feeding the `processes` table (demo-system-app.md). Sort assertions pin to a single rendered
// frame or to the stable `pid` ordering, never across sample ticks (cpuPercent re-orders every
// second by design).

const PANEL = '[data-sc-panel="panel.processes"]';

/** Boot the shell to a connected, rendered state with the Processes panel open (first-run default). */
async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-tab', { hasText: 'Processes' })).toBeVisible({
    timeout: 15_000,
  });
}

/** The visible cpuPercent cell values in one DOM snapshot (a single protocol call ≈ one frame). */
async function cpuColumn(page: Page): Promise<number[]> {
  const texts = await page.locator(`${PANEL} .sc-cell[data-col="cpuPercent"]`).allTextContents();
  return texts.map((text) => Number.parseFloat(text)).filter((value) => Number.isFinite(value));
}

test('the processes grid renders live host rows with the declared columns', async ({ page }) => {
  await boot(page);

  // Real host processes: the grid has rows with numeric pids (the filter row's cell matches the
  // same data-col hook and holds no number — filter, don't fail, on non-numeric cells).
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 15_000 });
  const pids = (await page.locator(`${PANEL} .sc-cell[data-col="pid"]`).allTextContents())
    .map((text) => Number.parseInt(text, 10))
    .filter((pid) => Number.isFinite(pid));
  expect(pids.length).toBeGreaterThan(0);
  for (const pid of pids) {
    expect(pid).toBeGreaterThanOrEqual(0);
  }
  await expect(
    page.locator(`${PANEL} .sc-cell[data-col="name"]`, { hasText: /./ }).first()
  ).toBeVisible();
});

test('rows update across a sample tick (cpuPercent stream is live)', async ({ page }) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 15_000 });

  // The server java process (and the sampler itself) burn CPU, so within a few 1s ticks at least
  // one visible cpuPercent value changes. Poll one-frame snapshots rather than racing a timer.
  const before = await cpuColumn(page);
  await expect
    .poll(async () => JSON.stringify(await cpuColumn(page)), { timeout: 15_000 })
    .not.toBe(JSON.stringify(before));
});

test('the declared default sort (cpuPercent desc) holds within a rendered frame', async ({
  page,
}) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 15_000 });

  // A snapshot taken mid-apply could interleave two ticks; accept the frame if it is sorted on
  // either of two consecutive reads rather than flaking on a razor's edge.
  const sortedDesc = (values: number[]): boolean =>
    values.every((value, i) => i === 0 || (values[i - 1] ?? 0) >= value);
  const first = await cpuColumn(page);
  if (!sortedDesc(first)) {
    await expect
      .poll(async () => sortedDesc(await cpuColumn(page)), { timeout: 10_000 })
      .toBe(true);
  }
  expect(first.length).toBeGreaterThan(0);
});
