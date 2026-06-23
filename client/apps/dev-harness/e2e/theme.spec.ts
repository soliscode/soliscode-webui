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

// M6.31 acceptance: copy a built-in → edit → save an owned user theme (persisted over WS_* → the server
// ThemeRepository) → it live-switches; built-in/app themes are read-only (copy-only, no delete).
test('theme editor: copy a built-in, save a user theme (live-switch), built-ins read-only', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect(page.locator('.dockview-theme-light')).toHaveCount(1); // default = light

  // Open the theme editor.
  await page.locator('[data-themes-open]').click();
  const editor = page.locator('[data-theme-editor]');
  await expect(editor).toBeVisible();

  // Built-in themes are read-only: each row offers Copy but never Delete.
  const darkRow = editor.locator('.ant-list-item', { hasText: 'theme.dark' });
  await expect(darkRow.getByRole('button', { name: 'Copy' })).toBeVisible();
  await expect(editor.getByRole('button', { name: 'Delete' })).toHaveCount(0);

  // Copy the dark built-in → an owned draft; rename it.
  await darkRow.getByRole('button', { name: 'Copy' }).click();
  const nameInput = page.getByLabel('Theme name');
  await expect(nameInput).toBeVisible();
  await nameInput.fill('My Dark');

  // Save → WS_PUT theme to the real server ThemeRepository, then live-switch to the owned theme.
  await editor.getByRole('button', { name: 'Save' }).click();

  // Live-switch applied: the saved copy of the dark theme is active (dockview dark).
  await expect(page.locator('.dockview-theme-dark')).toHaveCount(1);
  await expect(page.locator('.dockview-theme-light')).toHaveCount(0);

  // The owned theme is now listed with a Delete action (only owned themes are deletable).
  const mineRow = editor.locator('.ant-list-item', { hasText: 'My Dark' });
  await expect(mineRow.getByRole('button', { name: 'Delete' })).toBeVisible();
});
