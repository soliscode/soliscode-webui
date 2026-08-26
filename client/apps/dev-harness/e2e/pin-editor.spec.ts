import { expect, test, openPanels } from './fixtures';

// ADR-0029 §6 (#148 slice 2), end to end in the real shell.
//
// The unit tests cover the editor's behaviour against a real SettingsService, and the vectors cover the
// emitted defaults. Neither can see the one thing this spec is for: the editor reaches the Settings
// dialog through a RENDER SLOT the shell supplies, and a slot that is never filled looks exactly like a
// slot that is — every other test stays green while the feature does not exist.
test('the view-toolbar pin list is editable, and unpinning moves the action to the overflow', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  // `prices-detail` declares `toolbars: {"view-toolbar": "pinned"}`, so the emitted default pins it and
  // it renders as an inline button — the behaviour `primary: true` used to give it at 1.1.
  const detail = toolbar.locator('[data-action="prices-detail"]');
  await expect(detail).toBeVisible();

  await page.locator('[data-action="settings"]').click();
  const dialog = page.locator('[data-settings-dialog]');
  await expect(dialog).toBeVisible();
  // The App tab: `view-toolbar` is app-scope only (a global list is shared across apps and holds
  // nothing app-invariant), so its editor appears there and nowhere else.
  await dialog.getByRole('tab', { name: /^App:/ }).click();
  const pins = dialog.locator('[data-pin-container="view-toolbar"]');
  await expect(pins).toBeVisible();

  await pins.getByLabel('Unpin Detail').click();
  await page.keyboard.press('Escape');

  // Unpinned: gone from the inline strip, but NOT gone from the surface — the overflow is still every
  // own-scope action's default home until slice 3 builds the menus that replace it.
  await expect(detail).toHaveCount(0);
  await toolbar.locator('[data-action="view-toolbar-overflow"]').click();
  await expect(page.locator('[data-action-overflow] [data-action="prices-detail"]')).toBeVisible();
  await page.keyboard.press('Escape');

  // Reset to inherited puts it back, which is the affordance a hidden setting has no row to offer.
  await page.locator('[data-action="settings"]').click();
  await dialog.getByRole('tab', { name: /^App:/ }).click();
  await dialog
    .locator('[data-pin-container="view-toolbar"]')
    .getByRole('button', { name: 'Reset to inherited' })
    .click();
  await page.keyboard.press('Escape');
  await expect(detail).toBeVisible();

  // Assert the reset actually PERSISTED, by reloading. `hasOverride` reads the optimistic local map
  // and is true the instant the click lands, so asserting "Reset is disabled" in the same page
  // proves nothing about the server — it was already true before the write left. Only a fresh load,
  // which repopulates settings from the server resource, distinguishes persisted from in-flight.
  //
  // The wait is for the settings service's debounced WS_PUT, the same one `settings.spec.ts` waits
  // on; it is not the assertion. Reloading without it raced the write and this spec failed — which
  // is the whole point of having replaced a sleep that WAS the assertion with one that is not.
  await page.waitForTimeout(1200);
  await page.reload();
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(detail).toBeVisible();
  await page.locator('[data-action="settings"]').click();
  await dialog.getByRole('tab', { name: /^App:/ }).click();
  await expect(
    dialog
      .locator('[data-pin-container="view-toolbar"]')
      .getByRole('button', { name: 'Reset to inherited' })
  ).toBeDisabled();
  await page.keyboard.press('Escape');
});
