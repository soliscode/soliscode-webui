import { expect, test } from '@playwright/test';

// M5.19 acceptance (#19): the metadata-driven form view submits an order through the full command
// lifecycle against the live monolith — a server-authoritative reject with a field error, then a
// fix-and-fill. Exercises METADATA → CommandForm → COMMAND → ACK → REJECT{field_errors} → RESULT.
test('order entry: submit → server reject (field error) → fix → result', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open the order-entry form view from the metadata-driven catalog.
  const open = page.locator('[data-panel="panel.order"]').first();
  await expect(open).toBeVisible();
  await open.click();

  // The form is generated from the command's params (forms-engine.md).
  const symbol = page.getByLabel('Symbol');
  const qty = page.getByLabel('Quantity');
  await expect(symbol).toBeVisible();
  const submit = page.getByRole('button', { name: 'Submit Order' });

  // A schema-valid order (qty ≥ 1) that the SERVER rejects: qty exceeds the position limit — a business
  // rule the client cannot mirror (forms.md T5). The reject's field error lands on the qty input.
  await symbol.fill('AAPL');
  await qty.fill('2000000');
  await expect(submit).toBeEnabled();
  await submit.click();
  // The reject's field_error maps onto the Quantity field specifically (forms.md T5), not just anywhere.
  const qtyItem = page.locator('.ant-form-item').filter({ hasText: 'Quantity' });
  await expect(qtyItem.getByText(/exceeds the position limit/)).toBeVisible({ timeout: 10_000 });

  // Correct the quantity and resubmit → the order fills (RESULT).
  await qty.fill('100');
  await expect(submit).toBeEnabled();
  await submit.click();
  await expect(page.getByText('Done.')).toBeVisible({ timeout: 10_000 });
});
