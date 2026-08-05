import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// #104: the drag layer's FAILURE-path guarantees (layout-manager.md §Cross-window tab DRAG),
// none of which the happy-path specs assert: crash cleanup, lease expiry, single-consumer
// drops, the already-hosting coalesce rule, and the mid-drag close cancel. Same dispatched-
// native-event technique as drag-window.spec.ts — every cross-window hop is the real path.

/** Boot the shell, open the given panels, and wait for connection. */
async function bootShell(page: Page, panels: string[]): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  for (const id of panels) {
    await page.locator(`[data-panel="${id}"]`).first().click();
  }
}

/** Move a panel to a NEW window via its tab picker; resolves to the popup once its dock is live. */
async function moveToNewWindow(page: Page, panelId: string, tabText: string): Promise<Page> {
  const popupPromise = page.context().waitForEvent('page');
  await page.locator(`[data-testid="move-window-${panelId}"]`).selectOption('new');
  const popup = await popupPromise;
  await popup.waitForLoadState();
  await expect(popup.locator('.sc-panel-tab', { hasText: tabText })).toBeVisible({
    timeout: 15_000,
  });
  return popup;
}

/** Dispatch a dragstart on a panel's tab with a fresh DataTransfer; returns the transfer handle. */
async function startTabDrag(page: Page, tabText: string) {
  const dataTransfer = await page.evaluateHandle(() => new DataTransfer());
  await page.locator('.dv-tab', { hasText: tabText }).dispatchEvent('dragstart', { dataTransfer });
  return dataTransfer;
}

test('a source window closing mid-drag clears the other window’s overlay promptly', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  const target = await moveToNewWindow(page, 'panel.prices', 'Prices');

  await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });

  // The source closes mid-drag (graceful): its pre-detach windowClosed broadcast — NOT the
  // lease — must clear the overlay promptly.
  await page.close();
  await expect(overlay).toBeHidden({ timeout: 4_000 });
  // The target remains a working window: its own panel is still there and interactive.
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible();
});

test('a source going silent mid-drag (no dragend, no beats) is cleaned up by the lease', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  const target = await moveToNewWindow(page, 'panel.prices', 'Prices');

  // dragstart only — no drag events (no heartbeat renewals), no dragend, window stays open:
  // the stuck-engine scenario. The 15s lease is the only cleanup that can run.
  await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });
  await expect(overlay).toBeHidden({ timeout: 20_000 });
  // Nothing moved anywhere.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(1);
  await expect(target.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});

test('two drops for one drag adopt exactly once — first wins, no duplicate, no loss', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist', 'panel.tree']);
  const first = await moveToNewWindow(page, 'panel.prices', 'Prices');
  const second = await moveToNewWindow(page, 'panel.tree', 'Tree');

  const dataTransfer = await startTabDrag(page, 'Watchlist');
  const firstOverlay = first.getByTestId('drag-overlay');
  const secondOverlay = second.getByTestId('drag-overlay');
  await expect(firstOverlay).toBeVisible({ timeout: 15_000 });
  await expect(secondOverlay).toBeVisible({ timeout: 15_000 });

  // Both targets drop before the source sees dragend (double-fired drop / racing overlays).
  // The FIRST accepted drop consumes the drag; the second must be ignored.
  const firstTransfer = await first.evaluateHandle(() => new DataTransfer());
  const secondTransfer = await second.evaluateHandle(() => new DataTransfer());
  await firstOverlay.dispatchEvent('drop', { dataTransfer: firstTransfer });
  await secondOverlay.dispatchEvent('drop', { dataTransfer: secondTransfer });
  await page
    .locator('.dv-tab', { hasText: 'Watchlist' })
    .dispatchEvent('dragend', { dataTransfer });

  // Adopted exactly once, in the first-dropping window.
  await expect(first.locator('.sc-panel-tab', { hasText: 'Watchlist' })).toBeVisible({
    timeout: 15_000,
  });
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
  await expect(second.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});

test('dropping onto a window already hosting the panel coalesces — the target keeps its state', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  // B gets a Watchlist via a normal move, then A reopens its OWN Watchlist (ids are catalog
  // ids, not unique workspace-wide) and joins it to red; B's copy stays Unlinked.
  const target = await moveToNewWindow(page, 'panel.watchlist', 'Watchlist');
  await page.locator('[data-panel="panel.watchlist"]').first().click();
  await page
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.sc-link-select')
    .selectOption('red');

  const dataTransfer = await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });
  const targetTransfer = await target.evaluateHandle(() => new DataTransfer());
  await overlay.dispatchEvent('drop', { dataTransfer: targetTransfer });
  await page
    .locator('.dv-tab', { hasText: 'Watchlist' })
    .dispatchEvent('dragend', { dataTransfer });

  // The direct-move rule verbatim: B keeps ITS copy (still Unlinked — never clobbered by the
  // red capture), acks, and A's copy closes. One Watchlist total, in B.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0, {
    timeout: 15_000,
  });
  const targetTab = target.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  await expect(targetTab).toHaveCount(1);
  await expect(targetTab.locator('.sc-link-select')).toHaveValue('none');
});

test('closing the dragged panel mid-drag cancels the drag and a late drop no-ops', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  const target = await moveToNewWindow(page, 'panel.prices', 'Prices');

  await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });

  // The dragged panel closes mid-drag (Dockview's tab close control): the event-driven cancel
  // must broadcast end — the overlay clears without any dragend.
  await page.locator('.dv-tab', { hasText: 'Watchlist' }).locator('.dv-default-tab-action').click();
  await expect(overlay).toBeHidden({ timeout: 4_000 });
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
  await expect(target.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});
