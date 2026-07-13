import { expect, test } from '@playwright/test';

// Issue #50: a metadata `type: 'builtin'` menu item (action `notifications`) renders in the menu bar and,
// on click, opens the builtin notification panel — the intended affordance (a notifications entry) vs
// reaching it only through the view catalog or an overflow toast.
test('a builtin notifications menu item opens the notification panel', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect(page.locator('.sc-grid').first()).toBeVisible({ timeout: 20_000 });

  const notifications = page.locator('[data-builtin="notifications"]');
  await expect(notifications).toBeVisible();
  await expect(notifications).toHaveText('Notifications');

  await notifications.click();

  // The notification panel's chrome (its severity filter) appears — the panel opened.
  await expect(page.getByText('All severities')).toBeVisible({ timeout: 10_000 });
});
