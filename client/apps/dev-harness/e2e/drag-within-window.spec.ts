import { expect, test } from './fixtures';

// #103 (demo-found, follow-up to #102): a WITHIN-window Dockview reposition must not strand the
// other windows' drop overlays. The failure mode: a group move disposes the original tab node, so
// the native dragend fires on a DETACHED node — no propagation path, the window-level listener
// never hears it, no `end` broadcast, and the overlay blocks the other window until the lease
// expires. The fix binds the end broadcast per-drag to the drag SOURCE node itself.
//
// Playwright cannot synthesize this drag natively (dragTo emits no HTML5 drag events against this
// dock), so the native events are dispatched stepwise — but the load-bearing machinery is all
// real: Dockview's droptarget executes the real group move off the dispatched drop (the tab node
// really is disposed), and the final dragend is dispatched on the original, genuinely detached
// node — exactly the event Chromium delivers after such a move.
test("a same-window tab reposition clears the other window's overlay promptly", async ({
  page,
  context,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-panel="panel.prices"]').first().click();
  await page.locator('[data-panel="panel.watchlist"]').first().click();
  await page.locator('[data-panel="panel.tree"]').first().click();

  // Window B: move Prices out via the picker; its overlay is what the bug strands.
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="move-window-panel.prices"]').selectOption('new');
  const target = await popupPromise;
  await target.waitForLoadState();
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  // Keep a handle to the ORIGINAL tab node — after the group move Dockview disposes it, and the
  // browser-accurate dragend targets that detached node.
  const tabHandle = await page
    .locator('.dv-tab', { hasText: 'Watchlist' })
    .elementHandle({ timeout: 15_000 });
  expect(tabHandle).not.toBeNull();
  if (tabHandle === null) {
    return;
  }
  const dataTransfer = await page.evaluateHandle(() => new DataTransfer());

  // Drag start: Dockview arms its panel transfer; the shell broadcasts intent → B overlays.
  await tabHandle.dispatchEvent('dragstart', { dataTransfer });
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });

  // Drop onto the RIGHT edge of the group content: Dockview's droptarget reads the armed panel
  // transfer + the event's client coordinates and executes the real split-move.
  const content = page.locator('.dv-content-container').first();
  const box = await content.boundingBox();
  expect(box).not.toBeNull();
  const rect = box ?? { x: 0, y: 0, width: 0, height: 0 };
  const at = {
    clientX: Math.round(rect.x + rect.width - 8),
    clientY: Math.round(rect.y + rect.height / 2),
  };
  await content.dispatchEvent('dragenter', { dataTransfer, ...at });
  await content.dispatchEvent('dragover', { dataTransfer, ...at });
  await content.dispatchEvent('drop', { dataTransfer, ...at });

  // The reposition really happened: Watchlist split into its own group (two groups, its old tab
  // node now detached), and nothing left the window.
  await expect(page.locator('.dv-groupview')).toHaveCount(2, { timeout: 15_000 });
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(1);
  const detached = await tabHandle.evaluate((el) => !el.isConnected);
  expect(detached).toBe(true);

  // The browser fires dragend on the DETACHED source node — dispatch exactly that. The overlay
  // in B must clear promptly (well under the 15s lease); pre-fix this is the bug: the end
  // broadcast never happens and the overlay sits until lease expiry.
  await tabHandle.dispatchEvent('dragend', { dataTransfer });
  await expect(overlay).toBeHidden({ timeout: 4_000 });

  // B untouched: still exactly its Prices panel, no adoption, no loss.
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible();
  await expect(target.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});
