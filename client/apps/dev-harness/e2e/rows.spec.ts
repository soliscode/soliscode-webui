import { expect, test } from '@playwright/test';

// M1.8 acceptance: the virtualized grid renders a large server-sorted viewport end to end and
// live-updates as prices tick (SUBSCRIBE → DELTA → PanelStore → SolisGrid DOM), without
// materializing all rows.
test('renders and live-updates the virtualized prices grid', async ({ page }) => {
  await page.goto('/');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // The simulator universe is 10k instruments; the grid virtualizes — only a window is in the DOM.
  await expect(page.getByTestId('total')).toHaveText('10000', { timeout: 15_000 });
  const rows = page.locator('.sc-grid-body .sc-row');
  await expect.poll(() => rows.count(), { timeout: 15_000 }).toBeGreaterThan(5);
  await expect.poll(() => rows.count()).toBeLessThan(500); // virtualized, not all 10k

  // Each rendered row carries a symbol and a price cell.
  await expect(page.locator('.sc-grid-body .sc-row').first().locator('.sc-cell')).not.toHaveCount(
    0
  );

  // The grid live-updates: its body content changes as conflated DELTAs arrive.
  const before = await page.locator('.sc-grid-body').textContent();
  await expect
    .poll(() => page.locator('.sc-grid-body').textContent(), { timeout: 10_000 })
    .not.toBe(before);
});
