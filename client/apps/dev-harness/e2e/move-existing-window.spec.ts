import { expect, test, openPanels } from './fixtures';

// #34 slice 3 (control reworked by #118): moving a panel into an EXISTING window sends the
// adoption DIRECTLY over the point-to-point seam (no new window, no adoptReady) — the target
// opens the panel with its captured state (link channel included) and the source commits
// transactionally, exactly like the new-window path. The user-facing surface is the cross-window
// tab DRAG, which Playwright cannot synthesize against this dock — so this spec drives
// MoveTargets through the __SC_MOVE_DEBUG seam (the #119 accessible surface is the follow-up).
test('a live window is a direct-adoption target; moving into it keeps the link intact', async ({
  page,
  context,
}) => {
  await page.addInitScript(() => {
    (globalThis as { __SC_MOVE_DEBUG?: boolean }).__SC_MOVE_DEBUG = true;
  });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');
  await page
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.sc-link-select')
    .selectOption('red');

  // First hop: Prices → a NEW window via the pop-out button (v1 path, gesture-safe) — this
  // window then publishes registry fragments.
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const target = await popupPromise;
  await target.waitForLoadState();
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  // The main's move surface learns the live target (its fragment arrived in the registry).
  const targets = (): Promise<string[]> =>
    page.evaluate(
      () =>
        (
          globalThis as {
            __scMoveTargets?: { targets(): { windowId: string }[] };
          }
        ).__scMoveTargets
          ?.targets()
          .map((t) => t.windowId) ?? []
    );
  await expect.poll(targets, { timeout: 15_000 }).not.toEqual([]);
  const targetValue = (await targets())[0];
  expect(targetValue).not.toBeUndefined();

  // Second hop: Watchlist → the EXISTING window. No popup this time — direct adoption, driven
  // through the seam (the user-facing path is the cross-window drag).
  await page.evaluate((windowId) => {
    (
      globalThis as {
        __scMoveTargets?: { moveToWindow(panelId: string, windowId: string): void };
      }
    ).__scMoveTargets?.moveToWindow('panel.watchlist', windowId);
  }, targetValue ?? '');
  const adoptedTab = target.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  await expect(adoptedTab).toBeVisible({ timeout: 15_000 });
  // Its link membership crossed with it (the #43/#58 membership contract).
  await expect(adoptedTab.locator('.sc-link-select')).toHaveValue('red');
  // Moved, not copied: the source no longer hosts it.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0);
});
