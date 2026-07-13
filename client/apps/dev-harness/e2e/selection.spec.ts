import { expect, test } from './fixtures';

// M6.21 (T20): row selection — single click, Ctrl/Cmd-click toggle, Shift-click range, and Space (keyed
// by rowKey). Exercised on the prices grid. Clipboard copy is covered by the grid unit tests.
test('selects rows via click, Ctrl/Cmd-click, Shift-click, and Space', async ({ page }) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Normalize any persisted filter/search so the top rows (SIM0000x) are the loaded window.
  await page.locator('.sc-search-input').fill('');
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // Single click selects one row (+ aria-selected).
  await page.locator('.sc-row[data-key="SIM00000"] [data-col="symbol"]').click();
  await expect(page.locator('.sc-row.sc-selected')).toHaveCount(1);
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveAttribute(
    'aria-selected',
    'true'
  );

  // Ctrl/Cmd-click adds a second, discontiguous row (sets the anchor to it).
  await page
    .locator('.sc-row[data-key="SIM00002"] [data-col="symbol"]')
    .click({ modifiers: ['ControlOrMeta'] });
  await expect(page.locator('.sc-row.sc-selected')).toHaveCount(2);

  // Shift-click selects the inclusive range from the anchor (SIM00002) to SIM00004 → 3 rows (replaces).
  await page
    .locator('.sc-row[data-key="SIM00004"] [data-col="symbol"]')
    .click({ modifiers: ['Shift'] });
  await expect(page.locator('.sc-row.sc-selected')).toHaveCount(3);
  await expect(page.locator('.sc-row[data-key="SIM00003"]')).toHaveAttribute(
    'aria-selected',
    'true'
  );

  // Space on the focused row (SIM00004, set by the last click) replaces the selection with that row.
  await page.locator('.sc-grid').press('Space');
  await expect(page.locator('.sc-row.sc-selected')).toHaveCount(1);
  await expect(page.locator('.sc-row[data-key="SIM00004"]')).toHaveAttribute(
    'aria-selected',
    'true'
  );
});
