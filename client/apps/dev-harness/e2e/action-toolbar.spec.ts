import { expect, test } from './fixtures';

// ADR-0019 Phase B (B3): the dev-harness prices view declares two view-scope actions. The view toolbar
// renders them through LabeledAction above the grid; `prices-detail` gates on `selection.count == 1`, so
// it's disabled with no selection and enables once exactly one row is selected. `prices-open-watchlist`
// dispatches an openPanel target.
test('view toolbar renders scoped actions with selection-aware enablement', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  await expect(toolbar).toBeVisible();
  const watchlist = toolbar.locator('[data-action="prices-open-watchlist"]');
  const detail = toolbar.locator('[data-action="prices-detail"]');
  await expect(watchlist).toBeVisible();

  // No selection yet → `Detail` (enabledWhen: selection.count == 1) is disabled.
  await expect(detail).toBeDisabled();

  // Select exactly one row → the selection store notifies → the toolbar re-evaluates → `Detail` enables.
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click();
  await expect(detail).toBeEnabled();

  // Selecting a second row (Ctrl/Cmd-click) breaks the `== 1` guard → disabled again.
  await page
    .locator('.sc-row[data-key="SIM00001"] .sc-cell')
    .first()
    .click({ modifiers: ['ControlOrMeta'] });
  await expect(detail).toBeDisabled();

  // The always-enabled action dispatches its openPanel target.
  await watchlist.click();
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toBeVisible();
});
