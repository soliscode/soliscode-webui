import { expect, test } from './fixtures';

// ADR-0019 Phase B (B4a-2): the dev-harness prices view declares a `bulk: "per-row"` command action
// (`bulk-order` → cmd.order, binding symbol ← row.symbol, qty ← 1). Invoked against a multi-row selection
// it fans out one command per selected row and raises a single partial-failure summary notification.
test('a per-row bulk command action fans out over the selection and summarizes the outcome', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  const toolbar = page.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]');
  const bulk = toolbar.locator('[data-action="bulk-order"]');
  // No selection → the action (enabledWhen: selection.count >= 1) is disabled.
  await expect(bulk).toBeDisabled();

  // Select two rows → the action enables.
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click();
  await page
    .locator('.sc-row[data-key="SIM00001"] .sc-cell')
    .first()
    .click({ modifiers: ['ControlOrMeta'] });
  await expect(bulk).toBeEnabled();

  // Fire the bulk action → one command per selected row → a single summary notification.
  await bulk.click();

  // The summary lands in the notification panel (never toast-only): open it and find the entry. Match the
  // shape rather than a fixed count, so the test is robust to how the simulator settles each order.
  await page.locator('[data-panel="panel.sc-notifications"]').first().click();
  await expect(page.getByText(/Order: \d+ of 2 submitted/).first()).toBeVisible({
    timeout: 15_000,
  });
});
