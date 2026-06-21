import { expect, test } from '@playwright/test';

// M6.21 (S2): full-text search (tables.md T9). The dev-harness `panel.prices` sets `search: true` with
// `symbol` searchable, so the grid renders a search box that ORs `contains` across searchable columns
// and the server evaluates it (SUBSCRIBE_UPDATE with an `any` group). Exercised through the shell.
test('searches the grid server-side via the search box', async ({ page }) => {
  // Generous max waits below (initial 10k-row snapshot + two search round-trips); give headroom past the
  // 30s suite default so a slow machine can't trip the wall-clock.
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Normalize: search + per-column filter autosave to the workspace — clear both, confirm the full grid.
  const search = page.locator('.sc-search-input');
  await expect(search).toBeVisible();
  await search.fill('');
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1, { timeout: 15_000 });
  await expect(page.locator('.sc-row[data-key="SIM00002"]')).toHaveCount(1);

  // Search "SIM00002" → an OR of `contains` over searchable columns; only that symbol matches.
  await search.fill('SIM00002');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(0, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="SIM00002"]')).toHaveCount(1);

  // Clear the search → the other rows return.
  const shell = page.locator('.sc-app-shell');
  const savedBefore = await shell.getAttribute('data-workspace-saved-revision');
  await search.fill('');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1, { timeout: 10_000 });
  // Don't leave the cleared search unsaved: wait for the autosave revision to advance so a reused server
  // doesn't restore this run's search into other specs (the workspace is owner-scoped, shared per run).
  await expect(shell).not.toHaveAttribute('data-workspace-saved-revision', savedBefore ?? '', {
    timeout: 5_000,
  });
});
