import { expect, test, openPanels } from './fixtures';

/**
 * #119: moving a panel to an existing window WITHOUT a drag.
 *
 * Cross-window tab drag was the only way, which left keyboard and no-drag users with no route at all
 * — and left everyone else guessing that dragging between windows was possible. The framework now
 * emits one global `chrome.move-to-window` action that inherits into every panel header, listing the
 * live windows by the panels they hold.
 *
 * The direction under test is deliberately the "put it back" one: a panel popped out, then sent home
 * from the popped-out window's own header. Nothing about the control is special-cased to that — the
 * same list appears on every panel in every window — but it is the flow a user asks for by name.
 */
test('moves a panel to another window from the panel header, with no drag', async ({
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
  await expect(page.locator('[data-sc-panel="panel.prices"]')).toHaveCount(0);

  // The control lives in the panel header's overflow, beside the settings gear.
  await popped.locator('[data-action="panel-header-overflow"]').first().click();
  const menu = popped.locator('[data-action-overflow] [role="menu"]').first();
  await expect(menu).toBeVisible();
  await menu.locator('[data-submenu="Move to window"]').click();

  // The windows are named by what they hold — the main window says so, and says what is in it.
  const targets = popped.locator('[role="menu"][data-menu-level="1"]');
  const mainEntry = targets.getByRole('menuitem', { name: /^Main window/ });
  await expect(mainEntry).toBeVisible({ timeout: 10_000 });
  // And the list always offers a new window, so it is never empty (§7 would disable an empty one).
  await expect(targets.getByRole('menuitem', { name: 'New window…' })).toBeVisible();

  await mainEntry.click();

  // Adopted by the main window, gone from the one it was in — the same transaction the drag runs.
  await expect(page.locator('[data-sc-panel="panel.prices"]')).toBeVisible({ timeout: 15_000 });
  await expect(popped.locator('[data-sc-panel="panel.prices"]')).toHaveCount(0);
});

test('the same move is reachable by keyboard alone (the point of #119)', async ({
  page,
  context,
}) => {
  // Drag was the only route to an existing window, so this flow had no keyboard equivalent at all.
  // The assertion is deliberately about KEYS, not about the DOM: the items were in the DOM during the
  // drag era too — what they were not was reachable. Driven from the MAIN window, which is the one a
  // test can reliably deliver keys to; the control is identical in every window (test above moves the
  // other way, by pointer, from the popped-out one).
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  // A second window to aim at: pop Prices out, leaving Watchlist here.
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const popped = await popupPromise;
  await popped.waitForLoadState();
  await expect(popped.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  // Open Watchlist's header overflow with the keyboard.
  const header = page.locator('.sc-panel-header[data-panel-header="panel.watchlist"]');
  await header.locator('[data-action="panel-header-overflow"]').press('Enter');
  const menu = page.locator('[data-action-overflow] [role="menu"]').first();
  await expect(menu).toBeVisible();

  // Arrow DOWN to the item — it sits among the panel's own actions, so what is asserted is that the
  // roving focus REACHES it, not that it is first. Until this slice no submenu could be reached this
  // way at all: the focus scan looked at direct children only, and a submenu's trigger sits one level
  // down inside the wrapper its flyout is anchored to.
  const item = menu.locator('[data-submenu="Move to window"]');
  for (
    let press = 0;
    press < 12 && !(await item.evaluate((el) => el === document.activeElement));
    press += 1
  ) {
    await page.keyboard.press('ArrowDown');
  }
  await expect(item).toBeFocused();

  // ArrowRight opens the values and puts focus on the first, which is what a menu owes a submenu.
  await page.keyboard.press('ArrowRight');
  const targets = page.locator('[role="menu"][data-menu-level="1"]');
  // Named, not "whichever came first": with one peer the list is [that window, New window…], and an
  // unnamed `.first()` would keep passing while silently asserting something else the day a second
  // peer exists.
  await expect(targets.getByRole('menuitem', { name: /^Prices/ })).toBeFocused();
  await page.keyboard.press('Enter');

  // The panel left this window for the other one — by keys alone, no pointer past the pop-out.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toHaveCount(0, {
    timeout: 15_000,
  });
  await expect(popped.locator('[data-sc-panel="panel.watchlist"]')).toBeVisible({
    timeout: 15_000,
  });
});

test('the last entry opens a NEW window and moves the panel into it', async ({ page, context }) => {
  // The other half of the control, and the branch nothing else covers: "New window…" carries a
  // sentinel value, and a comparison against it that was inverted or deleted would send `panelOpen`
  // to a window id of "\u0000new-window" — closing the panel into a ten-second limbo before the
  // transaction gave up and reopened it. Every other test picks a real window.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');

  const header = page.locator('.sc-panel-header[data-panel-header="panel.prices"]');
  await header.locator('[data-action="panel-header-overflow"]').first().click();
  const menu = page.locator('[data-action-overflow] [role="menu"]').first();
  await menu.locator('[data-submenu="Move to window"]').click();

  const targets = page.locator('[role="menu"][data-menu-level="1"]');
  const newWindow = targets.getByRole('menuitem', { name: 'New window…' });
  await expect(newWindow).toBeVisible({ timeout: 10_000 });
  // With no other window open this is the WHOLE list — which is why the control offers it: an empty
  // list is what §7 renders disabled, exactly when a user with one window wants a second.
  await expect(targets.getByRole('menuitem')).toHaveCount(1);

  const popupPromise = context.waitForEvent('page');
  await newWindow.click();
  const opened = await popupPromise;
  await opened.waitForLoadState();
  await expect(opened.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });
  await expect(page.locator('[data-sc-panel="panel.prices"]')).toHaveCount(0);
});
