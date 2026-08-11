import { expect, test } from '@playwright/test';

import { openPanelByTitle } from './helpers';

// #110: the demo has NO menu bar (its metadata declares no menus — the MenuBar renders nothing),
// and Notifications is reached through the panel-catalog dialog's synthetic entry instead.
test('the topbar has no menu; Notifications opens from the panel catalog dialog', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect(page.locator('.sc-grid').first()).toBeVisible({ timeout: 20_000 });

  // No menu landmark and no topbar Notifications button (the old Market menu is gone).
  await expect(page.getByRole('navigation', { name: 'Application menu' })).toHaveCount(0);
  await expect(page.locator('[data-builtin="notifications"]')).toHaveCount(0);

  // The catalog dialog lists Notifications; opening it lands the builtin panel in the dock.
  await openPanelByTitle(page, 'Notifications');
  await expect(page.getByText('All severities')).toBeVisible({ timeout: 10_000 });
});
