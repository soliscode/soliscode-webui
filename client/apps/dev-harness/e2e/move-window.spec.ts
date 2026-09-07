import { expect, test, linkPanelTo, openPanels } from './fixtures';

// #58 item 1 / #43 AC, in its ADR-0031 form: a CROSS-WINDOW MOVE keeps the panel's LINKS. The
// panel-header move control opens a new top-level window in the user's gesture (layout-manager.md
// §Cross-window move v1); the adoption handshake carries `instanceId` + `linkSources`, the target
// re-joins the source's channel, and broadcasts from the source window still reach the moved panel.
//
// This is the acceptance criterion that made an edge name an INSTANCE rather than a (window, panel)
// pair: under the latter, this very drag would leave every edge naming the panel's old home.
test('moving a linked panel to a new window keeps its links (broadcasts still reach it)', async ({
  page,
  context,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open Watchlist (the source) + Prices (the sink), and make Prices follow the Watchlist.
  await openPanels(page, 'panel.prices', 'panel.watchlist');
  await linkPanelTo(page, 'panel.prices', 'Watchlist');

  // Move the PRICES panel to a new window via its tab's move control (a real user gesture — the
  // window.open inside it is popup-safe).
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const moved = await popupPromise;
  await moved.waitForLoadState();
  await expect(moved.getByTestId('state')).toHaveText('connected');

  // The panel was ADOPTED with its edges: the new window's tab still names what it follows.
  const movedTab = moved.locator('.sc-panel-tab', { hasText: 'Prices' });
  await expect(movedTab.locator('.sc-link-indicator')).toHaveAccessibleName('Follows Watchlist', {
    timeout: 15_000,
  });
  // And the source window no longer hosts it (moved, not copied).
  await expect(page.locator('[data-sc-panel="panel.prices"]')).toHaveCount(0);

  // The link is LIVE, not just displayed: a user selection in the source window's watchlist
  // broadcasts on ITS OWN channel, and the MOVED panel in the other window highlights that symbol.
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
