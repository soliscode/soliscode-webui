import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// demo-system slice-1 acceptance (#114): the processes panel, end-to-end against the live monolith
// under the `demo-system` profile — the framework rendering demo-system.json with the OSHI source
// feeding the `processes` table (demo-system-app.md). The grid is a POOLED virtualizer: after a
// re-sort, DOM order is recycle order, not visual order — row order must be read via
// `aria-rowindex`, and sort assertions pin to a single evaluate() snapshot or the stable `pid`
// ordering, never across sample ticks (cpuPercent re-orders every second by design).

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

/**
 * The visible cpuPercent values in VISUAL order — one synchronous evaluate() (a true single-frame
 * snapshot), ordered by each row's aria-rowindex rather than DOM order (the pool recycles rows
 * LIFO, so DOM order is arbitrary after any re-sort).
 */
async function cpuByVisualOrder(page: Page): Promise<number[]> {
  return page.locator(PANEL).evaluate((panel) =>
    Array.from(panel.querySelectorAll('.sc-row[aria-rowindex]'))
      .map((row) => ({
        index: Number(row.getAttribute('aria-rowindex')),
        cpu: Number.parseFloat(
          row.querySelector('.sc-cell[data-col="cpuPercent"]')?.textContent ?? ''
        ),
      }))
      .filter((entry) => Number.isFinite(entry.index) && Number.isFinite(entry.cpu))
      .sort((a, b) => a.index - b.index)
      .map((entry) => entry.cpu)
  );
}

test('the processes grid renders live host rows with the declared columns', async ({ page }) => {
  await boot(page);

  // Real host processes: the grid has rows with numeric pids. The HEADER cell shares the
  // data-col hook and holds the label, not a number — filter, don't fail, on non-numeric cells.
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 15_000 });
  const pids = (await page.locator(`${PANEL} .sc-cell[data-col="pid"]`).allTextContents())
    .map((text) => Number.parseInt(text, 10))
    .filter((pid) => Number.isFinite(pid));
  expect(pids.length).toBeGreaterThan(0);
  await expect(
    page.locator(`${PANEL} .sc-cell[data-col="name"]`, { hasText: /./ }).first()
  ).toBeVisible();
});

test('rows update across a sample tick (cpuPercent stream is live)', async ({ page }) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 15_000 });

  // The server java process (and the sampler itself) burn CPU, so within a few 1s ticks at least
  // one visible cpuPercent value changes. Poll one-frame snapshots rather than racing a timer.
  const before = await cpuByVisualOrder(page);
  await expect
    .poll(async () => JSON.stringify(await cpuByVisualOrder(page)), { timeout: 15_000 })
    .not.toBe(JSON.stringify(before));
});

test('the declared default sort (cpuPercent desc) holds within a rendered frame', async ({
  page,
}) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row`).first()).toBeVisible({ timeout: 15_000 });

  const sortedDesc = (values: number[]): boolean =>
    values.every((value, i) => i === 0 || (values[i - 1] ?? 0) >= value);
  const first = await cpuByVisualOrder(page);
  expect(first.length).toBeGreaterThan(0);
  // The evaluate() snapshot is synchronous, but a poll guards the razor's edge where the read
  // lands between a data apply and its re-sort.
  if (!sortedDesc(first)) {
    await expect
      .poll(async () => sortedDesc(await cpuByVisualOrder(page)), { timeout: 10_000 })
      .toBe(true);
  }
});
