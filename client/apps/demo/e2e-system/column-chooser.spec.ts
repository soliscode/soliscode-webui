import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// #230 / ADR-0042: a column declared AVAILABLE BUT OFF (`"hidden": true`, metadataVersion 1.20), and
// the chooser that turns it on. demo-system's processes view declares `threadCount` that way — eight
// columns is already a wide panel, and a thread count is the kind of detail most users do not want on
// screen but some need.
//
// Against the real monolith because the fence is a SERVER rule: the document publishes at 1.20, the
// server validates the all-hidden refusal, and the client's reader is gated to match. A unit test can
// assert the gate; only this can assert that the bundled app actually ships the flag and the framework
// honours it — the gap #226 and #227 were both filed for ("no bundled app declared the control").

const PANEL = '[data-sc-panel="panel.processes"]';
// The processes panel has ONE view, so its toolbar is FOLDED into the panel header (#158) and is not
// inside the panel element — addressed by its own `data-view-toolbar`, as kill-process.spec.ts does.
const TOOLBAR = '.sc-view-toolbar[data-view-toolbar="panel.processes/processes"]';
const MENU = '.sc-col-menu';

async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-tab', { hasText: 'Processes' })).toBeVisible({
    timeout: 15_000,
  });
}

const headerCols = (page: Page): Promise<string[]> =>
  page
    .locator(`${PANEL} .sc-grid-header .sc-cell[data-col]`)
    .evaluateAll((cells) => cells.map((cell) => (cell as HTMLElement).dataset['col'] ?? ''));

test('a column declared hidden is off on arrival and the chooser turns it on', async ({ page }) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row[data-key]`).first()).toBeVisible({ timeout: 20_000 });

  // OFF on arrival, with nothing persisted — this is the declaration, not a remembered choice.
  const onArrival = await headerCols(page);
  expect(onArrival).not.toContain('threadCount');
  expect(onArrival).toContain('pid'); // …and the rest of the view is there

  // The chooser still LISTS it, which is the whole point of "available but off".
  const columns = page.locator(`${TOOLBAR} [data-action="chrome.columns"]`);
  await expect(columns).toBeVisible();
  await columns.click();
  await expect(page.locator(MENU)).toBeVisible();
  const row = page.locator(`${MENU} .sc-col-menu-item[data-col="threadCount"]`);
  await expect(row).toHaveCount(1);
  // Listed as UNCHECKED: the chooser shows the declared default, not an empty row.
  await expect(row.locator('.sc-col-menu-label')).toHaveAttribute('aria-checked', 'false');

  await row.locator('.sc-col-menu-label').click();
  await expect.poll(() => headerCols(page)).toContain('threadCount');

  // Reset returns it to the DECLARED state — off — rather than to "every column on".
  await columns.click();
  await page.locator(`${MENU} .sc-col-menu-reset`).click();
  await expect.poll(() => headerCols(page)).not.toContain('threadCount');
});
