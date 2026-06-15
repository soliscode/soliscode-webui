import { expect, test } from '@playwright/test';

// M1.7 acceptance: the full data path renders end to end — the window subscribes to the
// simulator-fed "prices" table, the conflated viewport renders rows, and they live-update as
// prices tick (SUBSCRIBE → SUBSCRIBED → DELTA → PanelStore → DOM).
test('renders and live-updates the simulator prices table', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // The viewport (first 0, last 19) renders 20 rows; total reflects the 50-instrument universe.
  await expect(page.locator('[data-testid="rows"] tr')).toHaveCount(20);
  await expect(page.getByTestId('total')).toHaveText('50');

  // Each row carries a symbol and a price.
  const firstRow = page.locator('[data-testid="rows"] tr').first();
  await expect(firstRow.getByTestId('price')).not.toBeEmpty();

  // The table live-updates: its rendered content changes as conflated DELTAs arrive.
  const before = await page.getByTestId('rows').textContent();
  await expect
    .poll(() => page.getByTestId('rows').textContent(), { timeout: 10_000 })
    .not.toBe(before);
});
