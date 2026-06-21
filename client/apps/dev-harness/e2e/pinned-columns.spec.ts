import { expect, test } from '@playwright/test';

// M6.21 (2d): pinned columns stay fixed during horizontal scroll. The dev-harness prices view pins
// `symbol` left and gives every column a fixed width that overflows the panel, so the grid renders in
// fixed-width sticky mode and the body scrolls horizontally. Exercised through the metadata-driven
// app shell (/shell.html), which resolves the column model + pin from the served view config.
test('pins the symbol column during horizontal scroll', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();

  const symbolHeader = page.locator('.sc-grid-header [data-col="symbol"]');
  await expect(symbolHeader).toHaveCount(1, { timeout: 15_000 });
  // The pinned column renders with sticky positioning.
  await expect(symbolHeader).toHaveCSS('position', 'sticky');

  const askHeader = page.locator('.sc-grid-header [data-col="askSize"]');
  const symbolBefore = await symbolHeader.boundingBox();
  const askBefore = await askHeader.boundingBox();

  // Scroll the body horizontally; the scroll handler mirrors it onto the header.
  await page.locator('.sc-grid-body').evaluate((el) => {
    el.scrollLeft = 500;
  });
  await page.waitForTimeout(100);

  const symbolAfter = await symbolHeader.boundingBox();
  const askAfter = await askHeader.boundingBox();

  // The pinned symbol column stays put; an unpinned (centre) column moves left with the scroll.
  expect(Math.abs((symbolAfter?.x ?? 0) - (symbolBefore?.x ?? 0))).toBeLessThan(2);
  expect(askAfter?.x ?? 0).toBeLessThan((askBefore?.x ?? 0) - 50);
});
