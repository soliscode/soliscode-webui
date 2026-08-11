import { expect, test } from './fixtures';

// ADR-0022 slice 4: the `window` dialog presentation — a detached dialog-only window (`#swpDialog`
// boot), named-target reuse, and the represent handoff back in-page.
test('settings detaches to a window and the switcher hands it back in-page', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open Settings (floating default) and switch it to the detached-window presentation.
  await page.getByRole('button', { name: 'Settings' }).click();
  await expect(page.locator('[data-present-as="window"]')).toBeVisible();
  const [popup] = await Promise.all([
    page.waitForEvent('popup'),
    page.locator('[data-present-as="window"]').click(),
  ]);

  // The popup boots the dialog-only root: settings content, no shell chrome, `window` active.
  await expect(popup.locator('[data-dialog-window="dialog.sc-settings"]')).toBeVisible({
    timeout: 15_000,
  });
  await expect(popup.locator('[data-settings-dialog]')).toBeVisible({ timeout: 15_000 });
  await expect(popup.locator('.sc-app-topbar')).toHaveCount(0);
  await expect(popup.locator('[data-present-as="window"]')).toHaveAttribute('aria-pressed', 'true');
  // The in-page surface is gone from the opener.
  await expect(page.locator('[data-settings-dialog]')).toHaveCount(0);

  // Re-invoking Settings in the opener re-targets the existing instance (no second popup).
  let extraPopup = false;
  page.once('popup', () => {
    extraPopup = true;
  });
  await page.getByRole('button', { name: 'Settings' }).click();
  await expect(popup.locator('[data-settings-dialog]')).toBeVisible();
  expect(extraPopup).toBe(false);

  // The popup's switcher hands the dialog back in-page: the launcher re-opens it as a drawer
  // and the detached window closes itself.
  await popup.locator('[data-present-as="drawer-right"]').click();
  await expect(page.locator('.ant-drawer-right [data-settings-dialog]')).toBeVisible({
    timeout: 10_000,
  });
  await expect.poll(() => popup.isClosed(), { timeout: 10_000 }).toBe(true);
  // The per-test workspace reset wipes the persisted presentation for later specs.
});
