import { expect, test, linkPanelTo, openPanels } from './fixtures';

// #34 slice 2 (OQ5, the decided default): multi-window workspaces persist and RESTORE. A panel
// moved to a second window survives closing everything: the reloaded main window offers the
// saved window in a non-modal prompt; each Reopen click is a user gesture (popup-safe) that
// boots a #swpRestoreKey window restoring its OWN fragment — link membership included. Dismiss
// tombstones the fragment (pruned from the document on the next save).

async function bootMain(page: import('@playwright/test').Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
}

/** Open Watchlist+Prices, link Prices to red, move Prices out, wait for the merged save. */
async function moveLinkedPricesOut(
  page: import('@playwright/test').Page,
  context: import('@playwright/test').BrowserContext
): Promise<import('@playwright/test').Page> {
  await openPanels(page, 'panel.prices', 'panel.watchlist');
  // A link, so the restore has framework state worth carrying: the panel FOLLOWS the watchlist.
  await linkPanelTo(page, 'panel.prices', 'Watchlist');

  // Capture the last saved revision BEFORE the move: the commit save (which merges the adopted
  // window's pre-ack fragment) must move it, proving the two-window document reached the server.
  const before = await page.locator('.sc-app-shell').getAttribute('data-workspace-saved-revision');

  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const moved = await popupPromise;
  await moved.waitForLoadState();
  await expect(moved.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });
  await expect
    .poll(async () => page.locator('.sc-app-shell').getAttribute('data-workspace-saved-revision'), {
      timeout: 15_000,
    })
    .not.toBe(before);
  return moved;
}

test('a moved-out window survives a full close: prompt → reopen → panel + link channel restored', async ({
  page,
  context,
}) => {
  await bootMain(page);
  const moved = await moveLinkedPricesOut(page, context);
  // Give the merge save a settled revision, then close EVERYTHING (windowClosed broadcasts are
  // irrelevant — fragments persist for non-live windows).
  const revision = await page
    .locator('.sc-app-shell')
    .getAttribute('data-workspace-saved-revision');
  expect(revision).not.toBeNull();
  await moved.close();
  // The secondary's close triggers the saver's retained-fragment merge; wait for that save too.
  await expect
    .poll(async () => page.locator('.sc-app-shell').getAttribute('data-workspace-saved-revision'), {
      timeout: 15_000,
    })
    .not.toBe(revision);
  await page.close();

  // A fresh main window: restores its own layout AND offers the saved secondary in the prompt.
  const fresh = await context.newPage();
  await bootMain(fresh);
  await expect(fresh.getByTestId('restore-prompt')).toBeVisible({ timeout: 15_000 });
  const reopenButton = fresh.locator('[data-testid^="restore-window-"]');
  await expect(reopenButton).toHaveCount(1);
  await expect(reopenButton).toContainText('1 panel');

  // Reopen: a user-gesture window.open booting #swpRestoreKey — the fragment restores with its
  // link membership (the #43/#58 membership contract, now across a full close).
  const restoredPromise = context.waitForEvent('page');
  await reopenButton.click();
  const restored = await restoredPromise;
  await restored.waitForLoadState();
  await expect(restored.getByTestId('state')).toHaveText('connected', { timeout: 15_000 });
  const restoredTab = restored.locator('.sc-panel-tab', { hasText: 'Prices' });
  await expect(restoredTab).toBeVisible({ timeout: 15_000 });
  // The edge survived save → close → reopen. Named, not coloured: the indicator says what it
  // follows, and its accessible name is the assertion because that is the cue a user actually reads.
  await expect(restoredTab.locator('.sc-link-indicator')).toHaveAccessibleName('Follows Watchlist');

  // The prompt entry clears once the restored window's fragment arrives live.
  await expect(fresh.getByTestId('restore-prompt')).toBeHidden({ timeout: 15_000 });
});

test('dismissing a saved window tombstones it: pruned from the document, gone after reload', async ({
  page,
  context,
}) => {
  await bootMain(page);
  const moved = await moveLinkedPricesOut(page, context);
  const revision = await page
    .locator('.sc-app-shell')
    .getAttribute('data-workspace-saved-revision');
  await moved.close();
  await expect
    .poll(async () => page.locator('.sc-app-shell').getAttribute('data-workspace-saved-revision'), {
      timeout: 15_000,
    })
    .not.toBe(revision);
  await page.close();

  const fresh = await context.newPage();
  await bootMain(fresh);
  await expect(fresh.getByTestId('restore-prompt')).toBeVisible({ timeout: 15_000 });
  const beforeDismiss = await fresh
    .locator('.sc-app-shell')
    .getAttribute('data-workspace-saved-revision');
  await fresh.locator('[data-testid^="dismiss-window-"]').click();
  await expect(fresh.getByTestId('restore-prompt')).toBeHidden();
  // The prune save commits the tombstone…
  await expect
    .poll(
      async () => fresh.locator('.sc-app-shell').getAttribute('data-workspace-saved-revision'),
      { timeout: 15_000 }
    )
    .not.toBe(beforeDismiss);

  // …so a reload offers nothing (the fragment is gone from the document, not merely hidden).
  await fresh.reload();
  await expect(fresh.getByTestId('state')).toHaveText('connected');
  await expect(fresh.locator('[data-sc-panel="panel.watchlist"]')).toBeVisible({
    timeout: 15_000,
  });
  await expect(fresh.getByTestId('restore-prompt')).toBeHidden();
});
