import { expect, test } from './fixtures';

// ADR-0019 Phase B (B4b): the dev-harness prices view declares two row actions (config.rowActions). A row
// right-click opens the row menu, selecting that row; `row-many` gates on `selection.count >= 2`, so it's
// disabled with one row and enabled after selecting two. `row-open-watchlist` dispatches an openPanel.
test('row context menu renders row actions with selection-aware enablement', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // Right-click a row → the menu opens (and the right-click selects that one row).
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click({ button: 'right' });
  const menu = page.locator('.sc-row-menu[data-row-menu]');
  await expect(menu).toBeVisible();
  await expect(menu.locator('[data-action="row-open-watchlist"]')).toBeVisible();
  await expect(menu.locator('[data-action="row-many"]')).toBeDisabled(); // only one row selected

  // Escape dismisses.
  await page.keyboard.press('Escape');
  await expect(menu).toHaveCount(0);

  // Select two rows, then right-click one of them (already selected) → the multi-set is kept, so the bulk
  // action enables.
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click();
  await page
    .locator('.sc-row[data-key="SIM00001"] .sc-cell')
    .first()
    .click({ modifiers: ['ControlOrMeta'] });
  await page.locator('.sc-row[data-key="SIM00001"] .sc-cell').first().click({ button: 'right' });
  await expect(page.locator('.sc-row-menu [data-action="row-many"]')).toBeEnabled();

  // Clicking an action dispatches its openPanel target and dismisses the menu.
  await page.locator('.sc-row-menu [data-action="row-open-watchlist"]').click();
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toBeVisible();
  await expect(page.locator('.sc-row-menu')).toHaveCount(0);
});

// ADR-0019 B5a: a row `command`-target action opens the command's form modal prefilled from its bind
// (here symbol ← row.key, qty ← the literal 1).
test('a row command action opens the command form modal prefilled from its bind', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click({ button: 'right' });
  await page.locator('.sc-row-menu [data-action="row-order"]').click();

  const modal = page.getByRole('dialog');
  await expect(modal).toBeVisible();
  await expect(page.locator('.sc-row-menu')).toHaveCount(0); // the menu dismissed on invoke
  // The order form (cmd.order) is prefilled from the bind: qty = 1 (literal), symbol = the row key.
  await expect(modal.getByRole('spinbutton')).toHaveValue('1');
  await expect(modal.getByRole('textbox').first()).toHaveValue('SIM00000');
});
