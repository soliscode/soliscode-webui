import { expect, test, linkPanelTo, openPanels, openCatalog, closeCatalog } from './fixtures';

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
  await openPanels(page, 'panel.prices', 'panel.watchlist');
  // Watchlist FOLLOWS Prices. Drawn before either panel moves, so BOTH ends of the edge change
  // window during the test: Prices leaves for B by the picker, Watchlist follows it by the drag.
  // An edge names panel INSTANCES (ADR-0031), which is exactly what makes that survivable.
  await linkPanelTo(page, 'panel.watchlist', 'Prices');

  // Window B: move Prices out via the existing picker (a real user gesture — popup-safe), which
  // leaves a live second window publishing registry fragments.
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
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

  // Adopted in B with its links (the #43/#58 contract), gone from A. Read as a NAME rather than a
  // colour: the indicator resolves the source instance through B's own registry mirror, so this
  // asserts the edge arrived AND that the adopting window can still say what it points at.
  const adoptedTab = target.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  await expect(adoptedTab).toBeVisible({ timeout: 15_000 });
  await expect(adoptedTab.locator('.sc-link-indicator')).toHaveAccessibleName('Follows Prices', {
    timeout: 15_000,
  });
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});

/**
 * The same machinery in the OTHER direction — the one a user asks about as "how do I put it back".
 *
 * There is no "back": a popped-out window is a window, its panels are peers, and the move is the
 * same transaction whichever way it runs. That is worth a test rather than an argument, because the
 * asymmetry is easy to reintroduce: the drop overlay, the registry mirror and the adoption handshake
 * are all per-window, and a source that only ever drags AWAY from the main window would never
 * exercise the main window as an adopter. The second panel in the popped-out window is part of the
 * case, not scenery: it proves the drag moves the panel the user grabbed and leaves the window it
 * came from standing.
 */
test('a panel drags from a popped-out window back into the main one, leaving its neighbour behind', async ({
  page,
  context,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');

  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const popped = await popupPromise;
  await popped.waitForLoadState();
  await expect(popped.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  // The popped-out window becomes a REAL window: the user adds a second panel to it.
  const catalog = await openCatalog(popped);
  await catalog.locator('[data-panel="panel.watchlist"]').first().click();
  await closeCatalog(popped);
  await expect(popped.locator('.sc-panel-tab', { hasText: 'Watchlist' })).toBeVisible({
    timeout: 15_000,
  });

  // Drag Prices out of the SECONDARY window: the main window raises the drop overlay, and the drop
  // asks the secondary to run the move transaction toward it.
  const pricesTab = popped.locator('.dv-tab', { hasText: 'Prices' });
  const overlayInMain = page.getByTestId('drag-overlay');
  const dataTransfer = await popped.evaluateHandle(() => new DataTransfer());
  await pricesTab.dispatchEvent('dragstart', { dataTransfer });
  await expect(overlayInMain).toBeVisible({ timeout: 15_000 });
  const mainTransfer = await page.evaluateHandle(() => new DataTransfer());
  await overlayInMain.dispatchEvent('drop', { dataTransfer: mainTransfer });
  await pricesTab.dispatchEvent('dragend', { dataTransfer });

  await expect(page.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });
  await expect(popped.locator('[data-sc-panel="panel.prices"]')).toHaveCount(0);
  // The neighbour stays where the user put it — the move takes one panel, not the window.
  await expect(popped.locator('.sc-panel-tab', { hasText: 'Watchlist' })).toBeVisible();
});
