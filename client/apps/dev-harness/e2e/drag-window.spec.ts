import { expect, test } from './fixtures';

// #102 AC: dragging a panel tab between top-level windows (layout-manager.md §Cross-window tab
// DRAG). A native tab drag in window A broadcasts intent, window B raises its drop overlay, and a
// drop there asks A to run the EXISTING move transaction — link membership crosses intact. A
// cancelled drag (dragend, no drop) leaves both windows untouched. Playwright can't perform a real
// OS-level cross-window drag, so the native events are dispatched — the same DragEvents the
// browser would fire — while all cross-window traffic (broadcast, overlay, drop request, adoption)
// is the real production path.
test('dragging a linked tab onto another window moves the panel there; a cancelled drag does not', async ({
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

  // Window B: move Prices out via the existing picker (a real user gesture — popup-safe), which
  // leaves a live second window publishing registry fragments.
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="move-window-panel.prices"]').selectOption('new');
  const target = await popupPromise;
  await target.waitForLoadState();
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  const watchlistTab = page.locator('.dv-tab', { hasText: 'Watchlist' });
  const overlay = target.getByTestId('drag-overlay');
  const dataTransfer = await page.evaluateHandle(() => new DataTransfer());

  // CANCELLED drag: start → B's overlay raises; end without a drop → it clears, nothing moved.
  await watchlistTab.dispatchEvent('dragstart', { dataTransfer });
  await expect(overlay).toBeVisible({ timeout: 15_000 });
  await watchlistTab.dispatchEvent('dragend', { dataTransfer });
  await expect(overlay).toBeHidden({ timeout: 15_000 });
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(1);
  await expect(target.locator('.sc-panel-tab', { hasText: 'Watchlist' })).toHaveCount(0);

  // DROPPED drag: start again, drop on B's overlay, then the native dragend back in A — the
  // source executes its move transaction toward B.
  await watchlistTab.dispatchEvent('dragstart', { dataTransfer });
  await expect(overlay).toBeVisible({ timeout: 15_000 });
  const targetTransfer = await target.evaluateHandle(() => new DataTransfer());
  await overlay.dispatchEvent('drop', { dataTransfer: targetTransfer });
  await expect(overlay).toBeHidden();
  await watchlistTab.dispatchEvent('dragend', { dataTransfer });

  // Adopted in B with its link membership (the #43/#58 contract), gone from A.
  const adoptedTab = target.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  await expect(adoptedTab).toBeVisible({ timeout: 15_000 });
  await expect(adoptedTab.locator('.sc-link-select')).toHaveValue('red');
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});
