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

  // Reset is DISABLED first: nothing overrides the metadata default yet. Asserting the before-state is
  // what makes the enable below mean something — a Reset that was already enabled would pass either way.
  await expect(page.locator('[data-reset="grid.flashDurationMs"]')).toBeDisabled();

  // Edit the integer setting → optimistic: the value applies and Reset ENABLES. Reset's enabled state is
  // the whole signal now: #160 deleted the `data-source` badge ("set here" / "default" / "inherited from
  // …") because the button already carries the actionable half — whether this scope overrides — and the
  // badge was three variants of a label nobody acts on. This spec kept asserting the deleted badge, so it
  // has failed on `main` ever since, on a dialog that works.
  await flashRow.locator('input').fill('1234');
  await flashRow.locator('input').blur();
  await expect(page.locator('[data-reset="grid.flashDurationMs"]')).toBeEnabled();

  // Let the debounced WS_PUT persist, then reload (a fresh page, same subject).
  await page.waitForTimeout(1200);
  await page.reload();
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Reopen Settings → the value was loaded back from the server settings resource.
  await page.locator('[data-action="settings"]').click();
  await expect(page.locator('[data-setting-row="grid.flashDurationMs"] input')).toHaveValue('1234');

  // Reset the override (leave clean state for re-runs) → back to the metadata default, and Reset goes
  // disabled again because this scope no longer overrides anything.
  await page.locator('[data-reset="grid.flashDurationMs"]').click();
  await expect(page.locator('[data-reset="grid.flashDurationMs"]')).toBeDisabled();
  await expect(page.locator('[data-setting-row="grid.flashDurationMs"] input')).toHaveValue('250');
  await page.waitForTimeout(1200); // let the reset (empty-document PUT) persist before teardown
});
