import { expect, test } from './fixtures';

// #54 acceptance: the global settings dialog surfaces the app's metadata-declared settings, edits them
// optimistically (source badge + reset-to-inherited), and PERSISTS a global-scope value over WS_* (the
// server settings resource) so it survives a page reload (dev mode authenticates one synthetic subject).
test('settings dialog: edit a metadata-declared setting and persist it across a reload', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open the settings dialog from the topbar; it renders the app's metadata-declared settings.
  await page.locator('[data-action="settings"]').click();
  const dialog = page.locator('[data-settings-dialog]');
  await expect(dialog).toBeVisible();
  const flashRow = dialog.locator('[data-setting-row="grid.flashDurationMs"]');
  await expect(flashRow).toBeVisible();

  // Edit the integer setting → optimistic: the value applies, the source badge flips to "set here"
  // (data-source=global), and Reset enables.
  await flashRow.locator('input').fill('1234');
  await flashRow.locator('input').blur();
  await expect(flashRow.locator('[data-source="global"]')).toBeVisible();
  await expect(page.locator('[data-reset="grid.flashDurationMs"]')).toBeEnabled();

  // Let the debounced WS_PUT persist, then reload (a fresh page, same subject).
  await page.waitForTimeout(1200);
  await page.reload();
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Reopen Settings → the value was loaded back from the server settings resource.
  await page.locator('[data-action="settings"]').click();
  await expect(page.locator('[data-setting-row="grid.flashDurationMs"] input')).toHaveValue('1234');

  // Reset the override (leave clean state for re-runs) → back to the metadata default, source "default".
  await page.locator('[data-reset="grid.flashDurationMs"]').click();
  await expect(
    page.locator('[data-setting-row="grid.flashDurationMs"] [data-source="default"]')
  ).toBeVisible();
  await page.waitForTimeout(1200); // let the reset (empty-document PUT) persist before teardown
});
