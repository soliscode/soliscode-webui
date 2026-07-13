import { expect, test } from './fixtures';

// M6.21 (T23): keyboard navigation + a single focused cell. Arrows move the active cell, aria-activedescendant
// tracks it, and Home/End scroll the virtualizer (loading the target window). Exercised on the prices grid.
test('keyboard navigation moves the focused cell and scrolls the virtualizer to unloaded rows', async ({
  page,
}) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Normalize any persisted filter/search so the top rows (SIM0000x) are the loaded window.
  await page.locator('.sc-search-input').fill('');
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  const grid = page.locator('.sc-grid');
  // A cell click sets the active cell (and focuses the grid so keys flow); aria-activedescendant follows.
  await page.locator('.sc-row[data-key="SIM00000"] [data-col="symbol"]').click();
  await expect(page.locator('.sc-cell.sc-focus')).toHaveCount(1);
  const focusedId = await page.locator('.sc-cell.sc-focus').getAttribute('id');
  expect(focusedId).toBeTruthy();
  await expect(grid).toHaveAttribute('aria-activedescendant', focusedId ?? '');

  // ArrowDown → next row; ArrowRight → next column (exactly one focused cell throughout).
  await grid.press('ArrowDown');
  await expect(
    page.locator('.sc-row[data-key="SIM00001"] [data-col="symbol"].sc-focus')
  ).toHaveCount(1);
  await grid.press('ArrowRight');
  await expect(
    page.locator('.sc-row[data-key="SIM00001"] [data-col="price"].sc-focus')
  ).toHaveCount(1);
  await expect(page.locator('.sc-cell.sc-focus')).toHaveCount(1);

  // End → jump to the last row, scrolling the virtualizer so the (previously unloaded) row loads + focuses.
  await grid.press('End');
  await expect(page.locator('.sc-row[data-key="SIM09999"]')).toHaveCount(1, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="SIM09999"] .sc-focus')).toHaveCount(1);
});
