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
  test.setTimeout(60_000); // the lease itself is 15s; leave headroom for boot + popup + jitter
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  const target = await moveToNewWindow(page, 'panel.prices', 'Prices');

  // dragstart only — no drag events (no heartbeat renewals), no dragend, window stays open:
  // the stuck-engine scenario. The 15s lease is the ONLY cleanup that can run.
  await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });
  // It is the LEASE that clears it, not some premature cleanup path: the overlay must still be
  // up most of the way through the 15s TTL…
  await target.waitForTimeout(10_000);
  await expect(overlay).toBeVisible();
  // …and gone within the TTL remainder plus slack.
  await expect(overlay).toBeHidden({ timeout: 10_000 });
  // Nothing moved anywhere.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(1);
  await expect(target.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});

test('two drops for one drag adopt exactly once — single consumer, no duplicate, no loss', async ({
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
  // The contract is SINGLE-CONSUMER — exactly one adoption — not which of two racing worker
  // ports delivers first, so every assertion below is order-independent.
  const firstTransfer = await first.evaluateHandle(() => new DataTransfer());
  const secondTransfer = await second.evaluateHandle(() => new DataTransfer());
  await firstOverlay.dispatchEvent('drop', { dataTransfer: firstTransfer });
  await secondOverlay.dispatchEvent('drop', { dataTransfer: secondTransfer });
  await page
    .locator('.dv-tab', { hasText: 'Watchlist' })
    .dispatchEvent('dragend', { dataTransfer });

  // Moved out of the source…
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0, {
    timeout: 15_000,
  });
  // …and hosted by EXACTLY ONE of the two targets, exactly once (poll: adoption is async).
  await expect
    .poll(
      async () =>
        (await first.locator('[data-sc-panel="panel.watchlist"]').count()) +
        (await second.locator('[data-sc-panel="panel.watchlist"]').count()),
      { timeout: 15_000 }
    )
    .toBe(1);
});

test('dropping onto a window already hosting the panel coalesces — the target keeps its state', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  // B gets a Watchlist via a normal move and joins it to BLUE — a non-default state distinct
  // from the source's, so "kept its own state" is distinguishable from "recreated fresh". A
  // then reopens its OWN Watchlist (ids are catalog ids, not unique workspace-wide) on RED.
  const target = await moveToNewWindow(page, 'panel.watchlist', 'Watchlist');
  await target
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.sc-link-select')
    .selectOption('blue');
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

  // The direct-move rule verbatim: B keeps ITS copy — still BLUE, neither clobbered to the
  // source's red nor reset to a fresh default — acks, and A's copy closes. One Watchlist
  // total, in B.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0, {
    timeout: 15_000,
  });
  const targetTab = target.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  await expect(targetTab).toHaveCount(1);
  await expect(targetTab.locator('.sc-link-select')).toHaveValue('blue');
});

test('closing the dragged panel mid-drag cancels the drag — overlays clear with no dragend', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  const target = await moveToNewWindow(page, 'panel.prices', 'Prices');

  await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });

  // The dragged panel closes mid-drag (Dockview's tab close control): the event-driven cancel
  // must broadcast end — the overlay clears without any dragend ever firing.
  await page.locator('.dv-tab', { hasText: 'Watchlist' }).locator('.dv-default-tab-action').click();
  await expect(overlay).toBeHidden({ timeout: 4_000 });
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
  await expect(target.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});

test('a drop already recorded when the panel closes must not execute — the panel stays closed', async ({
  page,
}) => {
  await bootShell(page, ['panel.prices', 'panel.watchlist']);
  const target = await moveToNewWindow(page, 'panel.prices', 'Prices');

  const dataTransfer = await startTabDrag(page, 'Watchlist');
  const overlay = target.getByTestId('drag-overlay');
  await expect(overlay).toBeVisible({ timeout: 15_000 });

  // The drop lands FIRST (no dragend yet → the source records it as a pending, deferred drop)…
  const targetTransfer = await target.evaluateHandle(() => new DataTransfer());
  await overlay.dispatchEvent('drop', { dataTransfer: targetTransfer });
  await expect(overlay).toBeHidden();
  // …then the panel closes before dragend. The close-cancel must clear the recorded drop and
  // the deferred executor must revalidate — the drop may never move a just-closed panel.
  await page.locator('.dv-tab', { hasText: 'Watchlist' }).locator('.dv-default-tab-action').click();
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
  // dragend still arrives (bubbling to the window-level listener) — it must find nothing to do.
  await page.locator('body').dispatchEvent('dragend', { dataTransfer });

  // The user closed the panel: closed it stays. Never adopted by the target, not resurrected
  // at the source — give the would-be adoption a moment to (not) happen, then pin both sides.
  await page.waitForTimeout(1_000);
  await expect(target.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});
