import { type Page } from '@playwright/test';

import { expect, test, openPanels } from './fixtures';

// #230 / ADR-0042: the column chooser, reached by the framework's Columns control.
//
// End-to-end because the three things that can each be right alone and wrong together are the ACTION
// (does the shell's dispatch reach THIS view's grid?), the GRID (does the chooser open, and does a
// toggle rebuild the header?) and the PERSISTENCE (does the layout survive, and does Reset drop it?).
// The unit suites cover each half; only a real shell has the registry, the toolbar and the workspace.

const TOOLBAR = '.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]';
const MENU = '.sc-col-menu';

/**
 * The grid header's DATA columns, by id and in render order.
 *
 * The row-action column is filtered out: it is chrome rather than data — synthesised by the grid from
 * the view's row actions, never declared — so it is in the header and deliberately NOT in the chooser
 * (`ROW_ACTION_COLUMN_ID`, a `\u0000`-prefixed sentinel that cannot collide with a real ref). The
 * first run of this spec asserted it as a column, which is how it earned this comment.
 */
const headerOrder = (page: Page): Promise<string[]> =>
  page
    .locator('.sc-grid-header .sc-cell[data-col]')
    .evaluateAll((cells) =>
      cells
        .map((cell) => (cell as HTMLElement).dataset['col'] ?? '')
        .filter((id) => !id.startsWith('\u0000'))
    );

/** The chooser's rows, by id and in logical order — hidden columns included. */
const chooserOrder = (page: Page): Promise<string[]> =>
  page
    .locator(`${MENU} .sc-col-menu-item[data-col]`)
    .evaluateAll((rows) => rows.map((row) => (row as HTMLElement).dataset['col'] ?? ''));

async function openPrices(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });
}

test('the Columns control opens the chooser, hides a column, and Reset puts it back', async ({
  page,
}) => {
  await openPrices(page);
  expect(await headerOrder(page)).toEqual(['symbol', 'price', 'bidSize', 'askSize']);

  const columns = page.locator(TOOLBAR).locator('[data-action="chrome.columns"]');
  await expect(columns).toBeVisible();
  await columns.click();

  // The chooser lists every DECLARED column — not the table's schema, which has more.
  await expect(page.locator(MENU)).toBeVisible();
  // Exactly the declared columns — and NOT the row-action column the header carries beside them,
  // which is chrome the user must not be able to hide, reorder or pin.
  expect(await chooserOrder(page)).toEqual(['symbol', 'price', 'bidSize', 'askSize']);

  // Hide one: the header loses it, and the chooser closes on the deliberate action.
  await page.locator(`${MENU} .sc-col-menu-item[data-col="bidSize"] .sc-col-menu-label`).click();
  await expect(page.locator(MENU)).toHaveCount(0);
  await expect.poll(() => headerOrder(page)).toEqual(['symbol', 'price', 'askSize']);

  // The hidden column is still LISTED — which is how it comes back, and is the whole reason the
  // chooser lists what is not on screen.
  await columns.click();
  expect(await chooserOrder(page)).toEqual(['symbol', 'price', 'bidSize', 'askSize']);

  // Reset restores the declared layout.
  await page.locator(`${MENU} .sc-col-menu-reset`).click();
  await expect(page.locator(MENU)).toHaveCount(0);
  await expect.poll(() => headerOrder(page)).toEqual(['symbol', 'price', 'bidSize', 'askSize']);
});

/**
 * Reorder from inside the chooser, by keyboard. Alt+↓ is the half a header drag cannot do at all for a
 * hidden column — and it only works repeatedly because the chooser REOPENS across the host's rebuild,
 * focused on the row that moved.
 */
test('Alt+ArrowDown walks a column down the chooser list, and the header follows', async ({
  page,
}) => {
  await openPrices(page);

  await page.locator(TOOLBAR).locator('[data-action="chrome.columns"]').click();
  await expect(page.locator(MENU)).toBeVisible();

  const price = `${MENU} .sc-col-menu-item[data-col="price"] .sc-col-menu-label`;
  await page.locator(price).focus();
  await page.keyboard.press('Alt+ArrowDown');
  // The chooser survived the rebuild it caused, focused on the row that moved — without which the
  // second press below would have nothing to act on.
  await expect(page.locator(MENU)).toBeVisible();
  await expect(page.locator(price)).toBeFocused();
  await page.keyboard.press('Alt+ArrowDown');

  await expect.poll(() => chooserOrder(page)).toEqual(['symbol', 'bidSize', 'askSize', 'price']);

  // …and the grid header followed the logical order (`symbol` stays first — it is pinned left).
  await page.keyboard.press('Escape');
  await expect(page.locator(MENU)).toHaveCount(0);
  await expect.poll(() => headerOrder(page)).toEqual(['symbol', 'bidSize', 'askSize', 'price']);
});
