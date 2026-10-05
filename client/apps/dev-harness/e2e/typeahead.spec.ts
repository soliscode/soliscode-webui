import { expect, test, openPanels } from './fixtures';

// M6.42 (#53): full-table type-ahead. A keyboard prefix that matches no LOADED row falls back to a server
// LOCATE query (gated on the WELCOME "locate" capability), which returns the first match's absolute index
// in the full sorted order; the grid scrolls the virtualizer there and focuses the row. Exercised on the
// symbol-sorted prices grid (10k rows), where "SIM05" resolves to SIM05000 at index 5000 — far off-window.
test('type-ahead falls back to a server LOCATE to jump to an off-window match', async ({
  page,
}) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Normalize any persisted filter so the top rows (SIM0000x) are the loaded window. A persisted
  // SEARCH needs no clearing: since #223 the box is collapsed, and a restored search REVEALS it — so
  // a hidden box is the assertion that no search is narrowing these rows, which is stronger than the
  // blind `fill('')` this replaces.
  await expect(page.locator('.sc-search')).toBeHidden();
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // Focus the grid on a top row so keydowns flow to the type-ahead handler.
  await page.locator('.sc-row[data-key="SIM00000"] [data-col="symbol"]').click();
  await expect(page.locator('.sc-cell.sc-focus')).toHaveCount(1);

  // Type a case-sensitive prefix no LOADED row matches (the window is SIM0000x–SIM004x). The grid asks the
  // server to LOCATE the first SIM05* row (SIM05000 at index 5000), scrolls it into view, and focuses it.
  const grid = page.locator('.sc-grid');
  await grid.pressSequentially('SIM05', { delay: 60 });
  await expect(page.locator('.sc-row[data-key="SIM05000"]')).toHaveCount(1, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="SIM05000"] .sc-focus')).toHaveCount(1);
});
