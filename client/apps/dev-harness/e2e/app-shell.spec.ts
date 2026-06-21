import { expect, test } from '@playwright/test';

// M3.13 acceptance: the metadata-driven React app shell renders its chrome from the served
// Application Definition and opens a table view — a Dockview panel hosting the vanilla SolisGrid wired
// end to end to a live subscription (METADATA → AppShell → open view → SUBSCRIBE → DELTA → grid).
test('app shell opens the prices table view and live-updates it', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // The shell renders the catalog/menu from metadata; both reference the prices view by title.
  const open = page.locator('[data-panel="panel.prices"]').first();
  await expect(open).toBeVisible();
  await expect(open).toHaveText('Prices');
  await open.click();

  // Opening the view mounts a Dockview panel hosting the grid, wired to the prices subscription.
  await expect(page.locator('.sc-grid')).toBeVisible();

  // The 10k-instrument universe is virtualized — only a window of rows is in the DOM.
  const rows = page.locator('.sc-grid-body .sc-row');
  await expect.poll(() => rows.count(), { timeout: 15_000 }).toBeGreaterThan(5);
  await expect.poll(() => rows.count()).toBeLessThan(500);

  // Column headers come from the view config (humanized refs).
  await expect(page.locator('.sc-grid-header .sc-cell').first()).toContainText('Symbol');

  // The grid live-updates as conflated DELTAs arrive.
  const before = await page.locator('.sc-grid-body').textContent();
  await expect
    .poll(() => page.locator('.sc-grid-body').textContent(), { timeout: 10_000 })
    .not.toBe(before);

  // Re-opening the same view focuses the existing panel rather than adding a second one.
  await open.click();
  await expect(page.locator('.sc-grid')).toHaveCount(1);
});
