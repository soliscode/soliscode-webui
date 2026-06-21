import { expect, test } from '@playwright/test';

// M3.13 acceptance: the app shell autosaves the workspace (the open panels + dock layout) and restores
// it on reload — WS_PUT on layout change → WS_GET + LayoutController.restore on load. The restored
// table panel re-subscribes, so it comes back live (doc 05 §Workspace; doc 09 owner-scoped by subject).
test('saves the workspace and restores the open view across a reload', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open the prices view, then wait for the debounced autosave to actually reach the server — the
  // shell publishes the saved revision as a data attribute, a deterministic signal (no fixed sleep).
  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-app-shell')).toHaveAttribute(
    'data-workspace-saved-revision',
    /\d+/,
    { timeout: 5_000 }
  );

  // Reload: the shell restores the saved workspace with no menu/catalog interaction. Measure the
  // time to an interactive restored workspace (L7 < 3s — mounting does not await data).
  const reloadStart = Date.now();
  await page.reload();
  await expect(page.getByTestId('state')).toHaveText('connected');

  // The prices grid comes back automatically (restored, not clicked) and is live again.
  await expect(page.locator('.sc-grid')).toBeVisible({ timeout: 8_000 });
  const interactiveMs = Date.now() - reloadStart;
  // eslint-disable-next-line no-console
  console.log(
    `[perf] workspace restore → interactive: ${String(interactiveMs)}ms (L7 gate < 3000ms)`
  );
  expect(interactiveMs).toBeLessThan(3000);
  await expect(page.locator('.sc-grid-header .sc-cell').first()).toContainText('Symbol');
  const rows = page.locator('.sc-grid-body .sc-row');
  await expect.poll(() => rows.count(), { timeout: 15_000 }).toBeGreaterThan(5);

  const before = await page.locator('.sc-grid-body').textContent();
  await expect
    .poll(() => page.locator('.sc-grid-body').textContent(), { timeout: 10_000 })
    .not.toBe(before);
});
