import { expect, test, openPanels } from './fixtures';

// M6.21 (2d): pinned columns stay fixed during horizontal scroll. The dev-harness prices view pins
// `symbol` left and gives every column a fixed width that overflows the panel, so the grid renders in
// fixed-width sticky mode and the body scrolls horizontally. Exercised through the metadata-driven
// app shell (/shell.html), which resolves the column model + pin from the served view config.
test('pins the symbol column during horizontal scroll', async ({ page }) => {
  // The retired sidebar used to eat 200px of dock width; without it the fixed-width columns can fit
  // and nothing overflows. Narrow the viewport so the grid still scrolls horizontally.
  await page.setViewportSize({ width: 1000, height: 720 });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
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
  // Wait for the MIRROR, not for a duration. This was a fixed 100 ms sleep, and it fails on a loaded
  // machine: the body scroll lands and the header's mirroring scroll handler has simply not run yet,
  // so the header cell is still at its unscrolled x and the test reads that as "the column did not
  // move". Measured while chasing it: body `scrollLeft` 200 (the clamped maximum), header
  // `scrollLeft` 200, cell x 900 → 700 — everything correct, just later than the budget. Polling the
  // condition removes the budget rather than widening one, which would only make the flake rarer.
  await expect
    .poll(async () => (await askHeader.boundingBox())?.x ?? 0, { timeout: 5_000 })
    .toBeLessThan((askBefore?.x ?? 0) - 50);

  const symbolAfter = await symbolHeader.boundingBox();
  const askAfter = await askHeader.boundingBox();

  // The pinned symbol column stays put; an unpinned (centre) column moves left with the scroll.
  expect(Math.abs((symbolAfter?.x ?? 0) - (symbolBefore?.x ?? 0))).toBeLessThan(2);
  expect(askAfter?.x ?? 0).toBeLessThan((askBefore?.x ?? 0) - 50);
});
