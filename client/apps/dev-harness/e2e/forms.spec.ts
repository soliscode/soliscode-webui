import { expect, openPanels, test } from './fixtures';

// #281 (ADR-0055): a form that edits one blotter row, with sections and param rules, against the live
// monolith. Place an order, pick it in the Amend form's control, and amend it: the identity loads from the
// scope (read-only), the row's quantity loads once, the limit price shows only for LIMIT, and a reason is
// required above 100. The conflict notice is pinned by row-edit-form.test.tsx: the simulator fills an order
// in 750 ms, so a row moving under a loaded form cannot be staged here without a race.
test('forms: a form edits a blotter row, with sections and param rules', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.order');

  // Place an order through the ordinary order form.
  await page.getByLabel('Symbol').fill('MSFT');
  await page.getByLabel('Quantity').first().fill('5');
  await page.getByRole('button', { name: 'Submit Order' }).click();
  await expect(page.getByText('Done.').first()).toBeVisible({ timeout: 10_000 });

  // Pick it in the Amend form's control: the form loads the row.
  await openPanels(page, 'panel.amend');
  const amend = page.locator('[data-sc-panel="panel.amend"]');
  await amend.locator('[data-param-control="Order"] .ant-select').click();
  // Newest first, and each fill is a child row with its own id: the order itself is the oldest entry.
  await page.locator('.ant-select-item-option', { hasText: 'MSFT' }).last().click();
  const orderId = amend.getByLabel('Order id');
  await expect(orderId).toHaveValue(/^ORD-\d+$/, { timeout: 10_000 });
  await expect(orderId).toBeDisabled(); // the identity, from the scope
  await expect(amend.getByLabel('Status')).toBeDisabled(); // enabledWhen: false
  const qty = amend.getByLabel('Quantity');
  await expect(qty).toHaveValue('5');

  // Sections: the layout's two titled sections.
  await expect(amend.locator('.sc-form-section-title')).toHaveText(['Order', 'Change']);

  // visibleWhen: the limit price appears only for a LIMIT price, and is then required.
  await expect(amend.getByLabel('Limit price')).toHaveCount(0);
  await amend.getByLabel('Price', { exact: true }).click();
  await page.locator('.ant-select-item-option', { hasText: 'LIMIT' }).click();
  const limit = amend.getByLabel('Limit price');
  await expect(limit).toBeVisible();
  const submit = amend.getByRole('button', { name: 'Amend Order' });
  await expect(submit).toBeDisabled();
  await limit.fill('101.25');

  // requiredWhen: above 100 a reason is required.
  await qty.fill('150');
  await expect(submit).toBeDisabled();
  await amend.getByLabel('Reason').fill('desk limit raised');
  await expect(submit).toBeEnabled();
  await submit.click();
  await expect(amend.getByText('Done.')).toBeVisible({ timeout: 10_000 });
});
