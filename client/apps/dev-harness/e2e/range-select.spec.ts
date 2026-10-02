import { expect, test, openPanels } from './fixtures';

// M6.42 (#53 slice 2): range selection across an unloaded anchor. Click a top row (the anchor), type-ahead
// to jump far down the 10k-row symbol-sorted grid (the LOCATE scroll unloads the anchor), then Shift-click a
// target. The anchor is no longer loaded, so the grid asks the server for the span's keys (gated on the
// WELCOME "range" capability) and selects the WHOLE span, including the unloaded rows between — so many rows
// end up selected, not just the single target a viewport-scoped fallback would give.
test('Shift-range across an unloaded anchor selects the full server-resolved span', async ({
  page,
}) => {
  test.setTimeout(45_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();

  // Normalize any persisted filter so the top rows (SIM0000x) are the loaded window. A persisted
  // SEARCH needs no clearing: since #223 the box is collapsed, and a restored search REVEALS it — so
  // a hidden box is the assertion that no search is narrowing these rows, which is stronger than the
  // blind `fill('')` this replaces.
  await expect(page.locator('.sc-search')).toBeHidden();
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // Click the top row → the selection anchor (SIM00000 at index 0), which also focuses the grid.
  await page.locator('.sc-row[data-key="SIM00000"] [data-col="symbol"]').click();
  await expect(page.locator('.sc-row[data-key="SIM00000"].sc-selected')).toHaveCount(1);

  // Type-ahead to SIM00080: the server LOCATE scrolls the virtualizer there, unloading the SIM00000 anchor.
  const grid = page.locator('.sc-grid');
  await grid.pressSequentially('SIM0008', { delay: 60 });
  await expect(page.locator('.sc-row[data-key="SIM00080"]')).toHaveCount(1, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(0); // the anchor is off-window now

  // Shift-click the target → the anchor is unloaded, so the off-window RANGE selects the whole span
  // [SIM00000..SIM00080]; the loaded rows within it are now selected (not just the single target).
  await page
    .locator('.sc-row[data-key="SIM00080"] [data-col="symbol"]')
    .click({ modifiers: ['Shift'] });
  await expect(page.locator('.sc-row[data-key="SIM00080"].sc-selected')).toHaveCount(1);
  // The span materialized across unloaded rows: many loaded rows in [0,80] are selected — a viewport-scoped
  // single-select fallback would leave exactly one selected.
  await expect
    .poll(async () => page.locator('.sc-row.sc-selected').count(), { timeout: 10_000 })
    .toBeGreaterThan(1);
});
