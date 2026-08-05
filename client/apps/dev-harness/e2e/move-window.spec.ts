import { expect, test } from './fixtures';

// #58 item 1 / #43 AC: a CROSS-WINDOW MOVE keeps the panel's link membership. The panel-header
// move control opens a new top-level window in the user's gesture (layout-manager.md §Cross-window
// move v1); the adoption handshake carries `framework.linkChannel`, the target re-joins the bus,
// and broadcasts from the source window still reach the moved panel.
test('moving a linked panel to a new window keeps its membership (broadcasts still reach it)', async ({
  page,
  context,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open Watchlist (the emitter) + Prices (the consumer) and join BOTH to red.
  await page.locator('[data-panel="panel.prices"]').first().click();
  await page.locator('[data-panel="panel.watchlist"]').first().click();
  const watchlistTab = page.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  const pricesTab = page.locator('.sc-panel-tab', { hasText: 'Prices' });
  await watchlistTab.locator('.sc-link-select').selectOption('red');
  await pricesTab.locator('.sc-link-select').selectOption('red');

  // Move the PRICES panel to a new window via its tab's move control (a real user gesture — the
  // window.open inside it is popup-safe).
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="move-window-panel.prices"]').selectOption('new');
  const moved = await popupPromise;
  await moved.waitForLoadState();
  await expect(moved.getByTestId('state')).toHaveText('connected');

  // The panel was ADOPTED with its membership: the new window's tab shows the red channel — the
  // framework-owned linkChannel survived the move (the AC's literal claim).
  const movedTab = moved.locator('.sc-panel-tab', { hasText: 'Prices' });
  await expect(movedTab.locator('.sc-link-select')).toHaveValue('red', { timeout: 15_000 });
  // And the source window no longer hosts it (moved, not copied).
  await expect(page.locator('[data-sc-panel="panel.prices"]')).toHaveCount(0);

  // Membership is LIVE, not just displayed: a user selection in the source window's watchlist
  // broadcasts on red, and the MOVED panel in the other window highlights that same symbol.
  const watchlist = page.locator('[data-sc-panel="panel.watchlist"]');
  await expect
    .poll(() => watchlist.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);
  const watchlistCell = watchlist
    .locator('.sc-grid-body .sc-row')
    .first()
    .locator('[data-col="symbol"]');
  const symbol = (await watchlistCell.textContent())?.trim() ?? '';
  expect(symbol).not.toBe('');
  await watchlistCell.click();

  const movedPrices = moved.locator('[data-sc-panel="panel.prices"]');
  await expect
    .poll(
      async () => {
        const selected = movedPrices.locator('.sc-row.sc-selected [data-col="symbol"]');
        return (await selected.count()) > 0
          ? ((await selected.first().textContent())?.trim() ?? undefined)
          : undefined;
      },
      { timeout: 15_000 }
    )
    .toBe(symbol);
});
