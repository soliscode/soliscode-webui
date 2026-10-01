import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels, openCatalog } from './fixtures';

// Always reset the server's active metadata to the baseline AFTER this test (success OR failure), so a
// shared-server suite never inherits v2 (which the pin/column specs would otherwise see).
test.afterEach(async ({ request }) => {
  await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
});

// Task 33 (O8, ADR-0021): an ALREADY-OPEN panel re-adopts an additive metadata change — a new column —
// in place, without a reload. Publishing v2 adds a `lastUpdate` column to the open prices view; the
// running client shows it on the same open grid, and a page-scoped sentinel proves no reload happened.
test('an open panel re-adopts an added column live, without a reload', async ({
  page,
  request,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Reset to the baseline definition first so the prices view starts WITHOUT the added column (and so a
  // prior run that left v2 active can't make this pass spuriously). The shell adopts the reset live.
  expect((await request.post(`${MONOLITH_BASE}/dev/metadata/reset`)).ok()).toBeTruthy();
  const catalog = await openCatalog(page);
  await expect(catalog.locator('[data-panel="panel.top-movers"]')).toHaveCount(0, {
    timeout: 10_000,
  });

  // Open the prices panel and wait for its grid; the Last Update column is not configured yet.
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible({ timeout: 10_000 });
  await expect(page.locator('.sc-grid-header .sc-cell', { hasText: 'Ask Size' })).toBeVisible();
  await expect(page.locator('.sc-grid-header .sc-cell', { hasText: 'Last Update' })).toHaveCount(0);

  // Plant a sentinel on the live page; a reload would wipe it, so its survival proves live re-adoption.
  await page.evaluate(() => {
    (globalThis as { __noReloadSentinel?: boolean }).__noReloadSentinel = true;
  });
  // Tag the live grid element; a panel remount (close + reopen) would create a fresh grid without the
  // tag, so its survival proves the column was re-adopted IN PLACE (no panel reload, no re-subscribe).
  await page.evaluate(() => {
    document.querySelector('.sc-grid')?.setAttribute('data-readopt-marker', '1');
  });

  // Publish v2 (adds the `lastUpdate` column to the open prices view) — the server pushes METADATA_UPDATE.
  expect((await request.post(`${MONOLITH_BASE}/dev/metadata/republish`)).ok()).toBeTruthy();

  // The OPEN panel re-adopts the new column in place — it appears on the same grid, no reopen, no reload.
  await expect(page.locator('.sc-grid-header .sc-cell', { hasText: 'Last Update' })).toBeVisible({
    timeout: 10_000,
  });
  // The tagged grid element survived ⇒ the panel was re-adopted in place, not torn down + remounted.
  await expect(page.locator('.sc-grid[data-readopt-marker="1"]')).toBeVisible();
  expect(
    await page.evaluate(() => (globalThis as { __noReloadSentinel?: boolean }).__noReloadSentinel)
  ).toBe(true);
});
