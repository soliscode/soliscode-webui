import { expect, test } from '@playwright/test';

// M6.21 (T9): quick search — a client-only "find in loaded rows" that highlights + jumps between matches
// within the currently-loaded viewport rows with zero server round-trip (distinct from the server-side
// full search). Every table grid exposes it. Exercised through the shell on the prices view.
test('quick-search highlights and jumps within loaded rows (no server round-trip)', async ({ page }) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Normalize any persisted server filter/search so the top rows (SIM0000x) are the loaded window.
  await page.locator('.sc-search-input').fill('');
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00003"]')).toHaveCount(1, { timeout: 15_000 });

  // Open quick search and find a loaded symbol — `SIM00003` is unique among the 5-digit symbols.
  await page.locator('.sc-quick-trigger').click();
  const input = page.locator('.sc-quick-input');
  await expect(input).toBeVisible();
  await input.fill('SIM00003');

  // The matching cell is highlighted and the counter reports "loaded rows" (not a server narrowing —
  // every other row is still present in the grid).
  await expect(page.locator('.sc-row[data-key="SIM00003"] .sc-qs-match')).toHaveCount(1);
  await expect(page.locator('.sc-quick-count')).toContainText('in loaded rows');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1); // unmatched rows stay loaded

  // Jump to the match → current marker + "i / N" counter.
  await page.locator('.sc-quick-btn[aria-label="Next match"]').click();
  await expect(page.locator('.sc-row[data-key="SIM00003"] .sc-qs-current')).toHaveCount(1);
  await expect(page.locator('.sc-quick-count')).toContainText('1 / 1 in loaded rows');

  // Close → highlights cleared, toolbar collapses back to the trigger.
  await page.locator('.sc-quick-btn[aria-label="Close find"]').click();
  await expect(page.locator('.sc-qs-match')).toHaveCount(0);
  await expect(page.locator('.sc-quick-trigger')).toBeVisible();
});
