import { expect, test } from './fixtures';

// #34 slice 3: moving a panel into an EXISTING window. The panel-tab move picker lists live
// registry windows; choosing one sends the adoption DIRECTLY over the point-to-point seam (no
// new window, no adoptReady) — the target opens the panel with its captured state (link channel
// included) and the source commits transactionally, exactly like the new-window path.
test('the move picker lists a live window; moving into it adopts the panel there (link intact)', async ({
  page,
  context,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-panel="panel.prices"]').first().click();
  await page.locator('[data-panel="panel.watchlist"]').first().click();
  await page
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.sc-link-select')
    .selectOption('red');

  // First hop: Prices → a NEW window (v1 path) — this window then publishes registry fragments.
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="move-window-panel.prices"]').selectOption('new');
  const target = await popupPromise;
  await target.waitForLoadState();
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  // The main's move picker learns the live target (its fragment arrived): a third option appears.
  const watchlistMove = page.locator('[data-testid="move-window-panel.watchlist"]');
  await expect
    .poll(() => watchlistMove.locator('option').count(), { timeout: 15_000 })
    .toBeGreaterThan(2);
  const targetValue = await watchlistMove.locator('option').nth(2).getAttribute('value');
  expect(targetValue).not.toBeNull();

  // Second hop: Watchlist → the EXISTING window. No popup this time — direct adoption.
  await watchlistMove.selectOption(targetValue ?? '');
  const adoptedTab = target.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  await expect(adoptedTab).toBeVisible({ timeout: 15_000 });
  // Its link membership crossed with it (the #43/#58 membership contract).
  await expect(adoptedTab.locator('.sc-link-select')).toHaveValue('red');
  // Moved, not copied: the source no longer hosts it.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});
