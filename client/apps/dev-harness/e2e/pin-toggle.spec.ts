import { expect, test } from './fixtures';

// M6.21 (T11/T12): pin/unpin toggle UI. The header column chooser (right-click) offers per-column
// left/right pin toggles; pinning re-derives the sticky render order and persists in view state.
test('pins and unpins columns via the header column chooser', async ({ page }) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await page.locator('.sc-search-input').fill('');
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // The dev-harness prices view pins `symbol` left by metadata; `price` starts unpinned.
  await expect(page.locator('.sc-grid-header [data-col="symbol"].sc-pinned')).toHaveCount(1);
  await expect(page.locator('.sc-grid-header [data-col="price"].sc-pinned')).toHaveCount(0);

  // Right-click the header → chooser; the symbol pin-left toggle reflects the effective (metadata) pin.
  // The toggle is a `menuitemcheckbox` (accessibility rework, #53), so its state is `aria-checked`, not
  // `aria-pressed` — resolveColumnModel surfaces the metadata `pinned` into the chooser descriptor (#66).
  await page.locator('.sc-grid-header').click({ button: 'right' });
  await expect(page.locator('.sc-col-menu')).toBeVisible();
  await expect(
    page.locator('.sc-col-menu-item[data-col="symbol"] .sc-col-pin[data-pin="left"]')
  ).toHaveAttribute('aria-checked', 'true');

  // Pin `price` left → it becomes sticky.
  await page.locator('.sc-col-menu-item[data-col="price"] .sc-col-pin[data-pin="left"]').click();
  await expect(page.locator('.sc-grid-header [data-col="price"].sc-pinned')).toHaveCount(1);

  // Reopen and unpin `symbol` (re-click its active left toggle) → it is no longer sticky.
  await page.locator('.sc-grid-header').click({ button: 'right' });
  await page.locator('.sc-col-menu-item[data-col="symbol"] .sc-col-pin[data-pin="left"]').click();
  await expect(page.locator('.sc-grid-header [data-col="symbol"].sc-pinned')).toHaveCount(0);
});
