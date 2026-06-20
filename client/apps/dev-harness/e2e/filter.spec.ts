import { expect, test } from '@playwright/test';

// M6.21 (F5): user filters (tables.md T8). The dev-harness `view.prices` enables `userFilter`, so the
// grid renders a per-column filter row. Typing into a column's input builds a structured filter that the
// server evaluates (SUBSCRIBE_UPDATE) and the membership narrows. Exercised through the shell.
test('filters the grid server-side via a per-column filter input', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-view="view.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-filter-row')).toBeVisible();

  // Normalize: the filter autosaves to the workspace, so a prior run / reused server may restore one —
  // clear it and confirm the unfiltered grid (symbols sort ascending, so SIM00001/2 are near the top).
  const symbolFilter = page.locator('.sc-filter-row [data-col="symbol"]');
  await symbolFilter.fill('');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1, { timeout: 15_000 });
  await expect(page.locator('.sc-row[data-key="SIM00002"]')).toHaveCount(1);

  // Filter symbol contains "SIM00001" → only that row matches (no other symbol contains it).
  await symbolFilter.fill('SIM00001');
  await expect(page.locator('.sc-row[data-key="SIM00002"]')).toHaveCount(0, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1);

  // Clear the filter → the other rows return (server re-admits the full membership).
  await symbolFilter.fill('');
  await expect(page.locator('.sc-row[data-key="SIM00002"]')).toHaveCount(1, { timeout: 10_000 });
});
