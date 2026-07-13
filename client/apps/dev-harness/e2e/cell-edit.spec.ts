import { expect, test } from './fixtures';

// M6.21 editing: a server-authoritative inline cell edit. The dev-harness prices view binds the
// (stable, key) `symbol` column's edit value to cmd.order's `qty`; an over-limit value is rejected by
// the simulator (POSITION_LIMIT), so the cell shows .sc-rejected + an inline message and a client
// notification is raised. Editing the key column avoids racing the live DELTAs on the value columns.
test('edits a cell, submits a command, and shows the server reject', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect
    .poll(() => page.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);

  // Double-click the first symbol cell → inline editor. Retry the open: the grid live-updates, so a
  // double-click can land mid-rebind and miss; toPass re-attempts until the editor is up.
  const symbolCell = page.locator('.sc-grid-body .sc-row [data-col="symbol"]').first();
  const editor = page.locator('.sc-cell-editor');
  await expect(async () => {
    await symbolCell.dblclick();
    await expect(editor).toBeVisible({ timeout: 1000 });
  }).toPass({ timeout: 10_000 });
  await editor.fill('2000000'); // exceeds the simulator's position limit
  await editor.press('Enter');

  // The cell settles to rejected with the SERVER's reason — "position limit" proves a real round-trip
  // (a client int64 validation error would never say that; 2000000 is a valid int64).
  await expect(symbolCell).toHaveClass(/sc-rejected/, { timeout: 10_000 });
  await expect(symbolCell).toHaveAttribute('title', /position limit/i);

  // The reject also lands in the notification panel (never toast-only): open it and find the entry.
  await page.locator('[data-panel="panel.sc-notifications"]').first().click();
  await expect(page.getByText(/Edit rejected/i).first()).toBeVisible({ timeout: 10_000 });
});
