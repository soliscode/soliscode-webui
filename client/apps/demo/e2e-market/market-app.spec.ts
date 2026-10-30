import type { Locator, Page } from '@playwright/test';

import { expect, test } from './fixtures';

// The example market app (#300/#301, doc 16 G5): examples/market/metadata/market.json, served by the
// stock demo shell with the finance pack installed as an operator installs it. No app code: every
// panel, link, command and the first-run layout come from the document.

const FINANCE = [
  { id: 'panel.order-book', root: '.sc-fin-ob', drawn: 'book' },
  { id: 'panel.depth-chart', root: '.sc-fin-dc', drawn: 'book' },
  { id: 'panel.depth-ladder', root: '.sc-fin-dl', drawn: 'book' },
  { id: 'panel.time-and-sales', root: '.sc-fin-ts', drawn: 'tape' },
] as const;

const panel = (page: Page, id: string): Locator => page.locator(`[data-sc-panel="${id}"]`);

async function boot(page: Page): Promise<void> {
  const bundle = page.waitForResponse(/\/packs\/finance\/finance-[^/]+\.js$/, { timeout: 30_000 });
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  // The finance pack came from the operator's packs directory (fails if the pack did not load).
  expect((await bundle).status()).toBe(200);
}

async function activate(page: Page, title: string): Promise<void> {
  await page
    .locator('.sc-panel-tab', { hasText: title })
    .getByText(title, { exact: true })
    .first()
    .click();
}

/** The blotter's order roots for `symbol` (collapsed, so only the roots are rows). */
const orderRows = (page: Page, symbol: string): Locator =>
  panel(page, 'panel.blotter').locator('.sc-row', {
    has: page.locator('.sc-cell[data-col="symbol"]', { hasText: symbol }),
  });

/** Submit an order through the document's order form and wait for its result. */
async function submitOrder(page: Page, symbol: string, qty: string): Promise<void> {
  await activate(page, 'Order Entry');
  const sym = page.getByLabel('Symbol', { exact: true });
  await expect(sym).toBeVisible({ timeout: 15_000 });
  await sym.fill(symbol);
  await page.getByLabel('Quantity', { exact: true }).fill(qty);
  await page.getByRole('button', { name: 'Submit Order' }).click();
  await expect(page.getByText('Done.')).toBeVisible({ timeout: 10_000 });
}

/** A symbol no earlier attempt used: a CI retry shares the simulator's book. */
const uniqueSymbol = (): string => `ZZ${String(Date.now())}`;

/**
 * Wait until the blotter holds every order placed so far. The shell's `data-ready` comes before the
 * panels subscribe, so an empty blotter proves nothing. A marker order placed now arrives after the
 * snapshot, so once its row is shown, every earlier order is in the blotter too.
 */
async function syncBlotter(page: Page): Promise<void> {
  const marker = uniqueSymbol();
  await submitOrder(page, marker, '1');
  await expect(orderRows(page, marker).first()).toBeAttached({ timeout: 15_000 });
}

/**
 * The order ids already in the blotter for `symbol` (call `syncBlotter` first). The grid virtualizes but
 * renders 8 rows past its viewport, and a retried suite places at most 6 orders, so every one is a row.
 */
async function orderIds(page: Page, symbol: string): Promise<Set<string>> {
  const keys = await orderRows(page, symbol).evaluateAll((rows) =>
    rows.map((row) => row.getAttribute('data-key') ?? '')
  );
  return new Set(keys.filter((key) => /^ORD-\d+$/.test(key)));
}

/** The order row for `symbol` that is not in `before`: this attempt's order, never an earlier one. */
async function newOrder(page: Page, symbol: string, before: Set<string>): Promise<Locator> {
  let id = '';
  await expect
    .poll(
      async () => {
        id = [...(await orderIds(page, symbol))].find((key) => !before.has(key)) ?? '';
        return id;
      },
      { timeout: 15_000 }
    )
    .not.toBe('');
  return panel(page, 'panel.blotter').locator(`.sc-row[data-key="${id}"]`);
}

/** Select `symbol` in the watchlist: the linked panels follow it. */
async function select(page: Page, symbol: string): Promise<void> {
  await activate(page, 'Watchlist');
  const watchlist = panel(page, 'panel.watchlist');
  await watchlist.locator('.sc-filter-row [data-col="symbol"]').fill(symbol);
  // VISIBLE rows only: the grid pools row elements, and a recycled row hidden with display:none keeps
  // the text of the symbol it last showed — so `.first()` alone can pick a hidden one (measured: two
  // matches, one display:none, whichever came first in the DOM decided the run).
  const row = watchlist
    .locator('.sc-row', { has: page.locator('.sc-cell[data-col="symbol"]', { hasText: symbol }) })
    .filter({ visible: true })
    .first();
  await expect(row).toBeVisible({ timeout: 15_000 });
  // Retried, short: a click that starts while the grid is still applying the filter can wait out the
  // whole test for a "stable" row (seen once in ten cold runs; not reproduced under measurement). What
  // the click DID is asserted by every caller, so a retry cannot turn a missed click into a pass.
  await expect(async () => {
    await row.locator('[data-col="symbol"]').click({ timeout: 2_000 });
  }).toPass({ timeout: 20_000 });
}

test('the first run opens the market layout, linked, with every finance panel and no problem', async ({
  page,
}) => {
  await boot(page);
  for (const title of [
    'Watchlist',
    'Depth Ladder',
    'Candles',
    'Order Book',
    'Time & Sales',
    'Depth Chart',
    'Blotter',
    'Order Entry',
  ]) {
    await expect(page.locator('.sc-panel-tab', { hasText: title }).first()).toBeAttached();
  }
  // The first-run links (defaultWorkspace.links): each finance panel and the blotter FOLLOW the watchlist.
  for (const id of [
    'panel.depth-ladder',
    'panel.candles',
    'panel.order-book',
    'panel.time-and-sales',
    'panel.depth-chart',
    'panel.blotter',
  ]) {
    const tab = page
      .locator('.sc-panel-tab')
      .filter({ has: page.locator(`[data-testid="popout-${id}"]`) });
    await expect(
      tab.locator('.sc-link-indicator'),
      `${id} follows the watchlist`
    ).toHaveAccessibleName('Follows Watchlist', { timeout: 15_000 });
  }
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);
});

test('a watchlist selection re-points every linked finance panel to that instrument', async ({
  page,
}) => {
  await boot(page);
  const symbol = 'SIM00003';
  await select(page, symbol);
  for (const fin of FINANCE) {
    const root = panel(page, fin.id).locator(fin.root);
    await expect(root, fin.id).toHaveAttribute('data-state', fin.drawn, { timeout: 20_000 });
  }
  // The ladder and the book name the selected instrument.
  await expect(panel(page, 'panel.depth-ladder').locator('.sc-fin-dl')).toHaveAttribute(
    'aria-label',
    `Depth ladder for ${symbol}`,
    { timeout: 15_000 }
  );
  // The candles draw for it (an ECharts canvas, no problem).
  await activate(page, 'Candles');
  await expect(panel(page, 'panel.candles').locator('canvas').first()).toBeVisible({
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);
});

test('order entry flows into the blotter as an order with its fills', async ({ page }) => {
  await boot(page);
  // A symbol of this attempt's own, so the row cannot be an earlier attempt's order.
  const symbol = uniqueSymbol();
  await submitOrder(page, symbol, '40');
  await activate(page, 'Blotter');
  const order = orderRows(page, symbol).first();
  await expect(order).toBeVisible({ timeout: 15_000 });
  // The simulator fills it (fillsPerOrder 3): the order reaches FILLED.
  await expect(order.locator('[data-col="status"]')).toHaveText('FILLED', { timeout: 15_000 });
});

test('a click on the ladder buys at that price (click to trade, mapped in the document)', async ({
  page,
}) => {
  await boot(page);
  await syncBlotter(page);
  await select(page, 'SIM00007');
  await activate(page, 'Depth Ladder');
  const ladder = panel(page, 'panel.depth-ladder').locator('.sc-fin-dl');
  await expect(ladder).toHaveAttribute('data-state', 'book', { timeout: 20_000 });
  // The middle row of however many fit: the first-run layout tiles eight panels, so the ladder is short.
  const rows = ladder.locator('tbody .sc-fin-dl__row');
  const count = await rows.count();
  expect(count).toBeGreaterThan(0);
  const row = rows.nth(Math.floor(count / 2));
  const bid = row.locator('td[data-trade="buy"]');
  await bid.hover();
  await page.waitForTimeout(700); // past the backstop's window: the pointer rests, nothing re-centers
  const price = await row.getAttribute('data-price');
  const before = await orderIds(page, 'SIM00007');
  await bid.click();
  await expect(ladder.locator('.sc-fin-dl__status')).toHaveText(
    `Buy 100 @ ${String(price)}: done`,
    { timeout: 10_000 }
  );

  // "done" is only the command's result: the order itself must reach the blotter, a BUY of 100 at the
  // clicked price, and fill there (the simulator places cmd.limitOrder like cmd.order, at its price).
  await activate(page, 'Blotter');
  const order = await newOrder(page, 'SIM00007', before);
  await expect(order).toBeVisible({ timeout: 15_000 });
  await expect(order.locator('[data-col="side"]')).toHaveText('BUY');
  await expect(order.locator('[data-col="qty"]')).toHaveText('100');
  const shown = (await order.locator('[data-col="price"]').textContent()) ?? '';
  expect(Number(shown.replace(/,/g, ''))).toBe(Number(price));
  await expect(order.locator('[data-col="status"]')).toHaveText('FILLED', { timeout: 15_000 });
});

test('an unlinked ladder keeps its instrument, and still has it after a reload (onUnlink keep, ADR-0050)', async ({
  page,
}) => {
  await boot(page);
  const ladder = panel(page, 'panel.depth-ladder').locator('.sc-fin-dl');
  const ladderTab = page
    .locator('.sc-panel-tab')
    .filter({ has: page.locator('[data-testid="popout-panel.depth-ladder"]') });
  await select(page, 'SIM00004');
  await expect(ladder).toHaveAttribute('aria-label', 'Depth ladder for SIM00004', {
    timeout: 15_000,
  });

  // Unlink the ladder from its header's overflow menu, as a user would.
  await activate(page, 'Depth Ladder');
  await page
    .locator('[data-panel-header="panel.depth-ladder"] [data-action="panel-header-overflow"]')
    .click();
  const menu = page.locator('[data-action-overflow] [role="menu"]').first();
  await expect(menu).toBeVisible();
  const savedRevision = (): Promise<string | null> =>
    page.locator('.sc-app-shell').getAttribute('data-workspace-saved-revision');
  // Read straight after the click: the unlink schedules a save, and the debounce folds any save still
  // pending into it, so the next revision holds the unlinked, kept state.
  await menu.getByRole('menuitem', { name: 'Unlink' }).click();
  const beforeSave = await savedRevision();
  await expect(ladderTab.locator('.sc-link-indicator')).toHaveCount(0);

  // A new selection moves the panels still linked — proven on the depth chart first, so the ladder's
  // assertion is about a state that WOULD have moved, not one that merely has not moved yet.
  await select(page, 'SIM00006');
  await expect(
    panel(page, 'panel.depth-chart').locator('[aria-label*="SIM00006"]').first()
  ).toBeAttached({ timeout: 20_000 });
  await expect(ladder).toHaveAttribute('aria-label', 'Depth ladder for SIM00004');

  // The kept instrument is framework state in the workspace. Wait for the save to land, then reload:
  // the unlinked ladder comes back on the same instrument, not unscoped.
  await expect.poll(savedRevision, { timeout: 15_000 }).not.toBe(beforeSave);
  await boot(page);
  await expect(ladder).toHaveAttribute('aria-label', 'Depth ladder for SIM00004', {
    timeout: 20_000,
  });
  await expect(ladderTab.locator('.sc-link-indicator')).toHaveCount(0);
});
