import { expect, test } from '@playwright/test';

// M6.23 acceptance: the runtime theme switcher repaints the ThemeEngine's `:root` variables and the
// dockview theme class live, with no resubscribe (theme-engine.md §Runtime switching).
test('color theme switch repaints :root tokens + the dockview theme class', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  const switcher = page.locator('[data-theme-switcher]');
  await expect(switcher).toBeVisible();

  const bg = (): Promise<string> =>
    page.evaluate(() => document.documentElement.style.getPropertyValue('--sc-color-bg'));

  // Default = built-in light theme: --sc-color-bg → neutral-50; dockview light.
  await expect.poll(bg).toBe('var(--sc-ref-neutral-50)');
  await expect(page.locator('.dockview-theme-light')).toHaveCount(1);

  // Switch to the built-in dark theme via the segmented control (a visible label, no portal).
  await switcher.getByText('dark', { exact: true }).click();

  // :root re-painted to the dark semantic remap; dockview switched to the dark class (no resubscribe).
  await expect.poll(bg).toBe('var(--sc-ref-neutral-950)');
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  await expect(page.locator('.dockview-theme-light')).toHaveCount(0);
});
