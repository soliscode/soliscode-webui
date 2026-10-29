import { expect, test, type Locator, type Page } from '@playwright/test';

import { linkPanelTo, openPanel } from './helpers';

// M7.25 acceptance (#25): the functional suite for the Market example app (demo profile → demo.json),
// end-to-end against the live monolith. Covers the example-app features from doc 02: the watchlist, the
// hierarchical order blotter, the order-entry command lifecycle, fill notifications, and panel linking
// (a watchlist selection re-points the chart + blotter, which FOLLOW it — ADR-0031) — including
// cross-window.

/** Boot the demo shell to a connected, rendered state (accept-all auth under the dev profile). */
async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-tab', { hasText: 'Watchlist' })).toBeVisible({
    timeout: 15_000,
  });
}

/** Bring a panel's tab to the front by its title (keep-mounted panels render even when not active). */
async function activate(page: Page, title: string): Promise<void> {
  await page
    .locator('.sc-panel-tab', { hasText: title })
    .getByText(title, { exact: true })
    .first()
    .click();
}

/** Submit an order through the metadata-driven order form and wait for the RESULT toast. */
async function submitOrder(page: Page, symbol: string, qty: string): Promise<void> {
  await activate(page, 'Order Entry');
  // `exact` disambiguates the order form's "Symbol"/"Quantity" inputs from the watchlist's
  // "Filter Symbol" filter input (a keep-mounted panel, so its filter row is in the DOM too).
  const sym = page.getByLabel('Symbol', { exact: true });
  await expect(sym).toBeVisible({ timeout: 15_000 });
  await sym.fill(symbol);
  await page.getByLabel('Quantity', { exact: true }).fill(qty);
  const submit = page.getByRole('button', { name: 'Submit Order' });
  await expect(submit).toBeEnabled();
  await submit.click();
  await expect(page.getByText('Done.')).toBeVisible({ timeout: 10_000 });
}

/** The blotter's root row for an order symbol (collapsed → only the order roots are present). */
function orderRow(page: Page, panelSelector: string, symbol: string): Locator {
  return page
    .locator(`${panelSelector} .sc-row`, {
      has: page.locator('.sc-cell[data-col="symbol"]', { hasText: symbol }),
    })
    .first();
}

/** Poll the symbol of the first selected (highlighted) row in a blotter panel. */
async function highlightedSymbol(page: Page, panelSelector: string): Promise<string | undefined> {
  const sel = page.locator(`${panelSelector} .sc-row.sc-selected [data-col="symbol"]`);
  return (await sel.count()) > 0
    ? ((await sel.first().textContent())?.trim() ?? undefined)
    : undefined;
}

test('boots with the full Market layout (watchlist, chart, blotter, order)', async ({ page }) => {
  await boot(page);
  for (const title of ['Watchlist', 'Price Chart', 'Blotter', 'Order Entry']) {
    await expect(page.locator('.sc-panel-tab', { hasText: title })).toBeVisible();
  }
  // The link-consuming panels stay mounted (keep-alive) even when they aren't the active tab.
  await expect(page.locator('[data-sc-panel="panel.watchlist"]')).toBeAttached();
  await expect(page.locator('[data-sc-panel="panel.blotter"]')).toBeAttached();
  await expect(page.locator('[data-sc-panel="panel.price-chart"]')).toBeAttached();

  // #92 in its ADR-0031 form: the market layout SHIPS already wired — asserted on a FRESH workspace
  // (this is the first spec/test, so no prior save; the first-run branch seeds the edges). Previously
  // the linking tests picked a channel manually, so a broken first-run seed passed green.
  //
  // The direction is new and is the point: under a shared red channel all three followed each other,
  // so selecting in the chart re-pointed the watchlist. Now the chart and blotter FOLLOW the
  // watchlist, and the watchlist follows nothing — which is what a user would have called correct.
  for (const title of ['Price Chart', 'Blotter']) {
    await expect(
      page.locator('.sc-panel-tab', { hasText: title }).locator('.sc-link-indicator')
    ).toHaveAccessibleName('Follows Watchlist');
  }
  for (const title of ['Watchlist', 'Order Entry']) {
    await expect(
      page.locator('.sc-panel-tab', { hasText: title }).locator('.sc-link-indicator')
    ).toHaveCount(0);
  }
});

test('an accepted order streams fills into the hierarchical blotter and notifies on fill', async ({
  page,
}) => {
  await boot(page);
  const symbol = `ZZ${String(Date.now())}`; // unique so this run's order is the only blotter root for it
  await submitOrder(page, symbol, '30');

  // A fill notification toast (SUCCESS, notification.fill) confirms the order completed end-to-end. One
  // order → one fill notification (not rate-collapsed); asserted right after RESULT so the auto-retrying
  // toBeVisible catches it within the toast's on-screen window.
  await expect(page.locator('.sc-toast').filter({ hasText: 'filled' })).toBeVisible({
    timeout: 15_000,
  });

  // The blotter lists the order as a hierarchy root; its executions are hidden until expanded.
  await activate(page, 'Blotter');
  const row = orderRow(page, '[data-sc-panel="panel.blotter"]', symbol);
  await expect(row).toBeVisible({ timeout: 15_000 });
  // The row key is the clean order id; the first-column cell text also carries the expand caret glyph.
  const orderId = (await row.getAttribute('data-key')) ?? '';
  expect(orderId).toMatch(/^ORD-\d+$/);

  const blotter = page.locator('[data-sc-panel="panel.blotter"]');
  await expect(blotter.locator(`.sc-row[data-key="${orderId}-E1"]`)).toHaveCount(0); // collapsed
  await row.locator('.sc-caret-toggle').click();
  await expect(blotter.locator(`.sc-row[data-key="${orderId}-E1"]`)).toHaveCount(1, {
    timeout: 10_000,
  });
});

test('same-window linking: a watchlist selection highlights the linked blotter order', async ({
  page,
}) => {
  await boot(page);
  const symbol = 'SIM00001'; // a real prices/watchlist symbol, so the watchlist can emit it
  await submitOrder(page, symbol, '30');

  // The blotter must already carry the order so the link has something to highlight.
  await activate(page, 'Blotter');
  await expect(orderRow(page, '[data-sc-panel="panel.blotter"]', symbol)).toBeVisible({
    timeout: 15_000,
  });

  // The chart and the blotter each FOLLOW the watchlist — two directed edges pointing at one source
  // (ADR-0031), which is the fan-out case: the chart consumes via `resubscribe` (the proven
  // symbols-chart mechanism), the blotter via `highlight`. Under colour channels this was a join
  // per panel INCLUDING the emitter's; the direct model configures only the sinks.
  //
  // The demo seeds exactly these two edges on first run (demo.json `defaultWorkspace.links`, ADR-0049), so they are
  // asserted as a PRECONDITION rather than re-drawn here — the picker would refuse a source the
  // panel already follows, and asserting it pins the seeding that a first-run user depends on. The
  // control itself is driven by the cross-window test below and by dev-harness/linking.spec.ts.
  for (const [panelId, title] of [
    ['panel.price-chart', 'Price Chart'],
    ['panel.blotter', 'Blotter'],
  ] as const) {
    const tab = page
      .locator('.sc-panel-tab')
      .filter({ has: page.locator(`[data-testid="popout-${panelId}"]`) });
    await expect(
      tab.locator('.sc-link-indicator'),
      `${title} follows the watchlist`
    ).toHaveAccessibleName('Follows Watchlist', { timeout: 15_000 });
  }

  // Filter the watchlist to the symbol and select it (a user selection → emit on its own channel).
  await activate(page, 'Watchlist');
  const watchlist = page.locator('[data-sc-panel="panel.watchlist"]');
  await watchlist.locator('.sc-filter-row [data-col="symbol"]').fill(symbol);
  const wlRow = orderRow(page, '[data-sc-panel="panel.watchlist"]', symbol);
  await expect(wlRow).toBeVisible({ timeout: 15_000 });
  await wlRow.locator('[data-col="symbol"]').click();

  // The blotter (a keep-mounted consumer) highlights the matching order — the link fan-out end-to-end.
  await activate(page, 'Blotter');
  await expect
    .poll(() => highlightedSymbol(page, '[data-sc-panel="panel.blotter"]'), { timeout: 10_000 })
    .toBe(symbol);
});

test('cross-window linking: a selection in one window re-points the blotter in another', async ({
  context,
}) => {
  const win1 = await context.newPage();
  const win2 = await context.newPage();
  await boot(win1);
  // win2 is a SECOND normal window: under multi-window v2 (#34) the live win1 holds the
  // main-window identity claim, so win2 boots as an EMPTY scratch secondary (no restore, no
  // defaults — two tabs no longer duplicate the workspace). Open its Blotter from the catalog.
  await win2.goto('/shell.html');
  await expect(win2.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(win2.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await openPanel(win2, 'panel.blotter');
  await expect(win2.locator('.sc-panel-tab', { hasText: 'Blotter' })).toBeVisible({
    timeout: 15_000,
  });

  const symbol = 'SIM00002';
  // Submit in win1; the blotter book is shared monolith state, so win2's blotter sees the order too.
  await submitOrder(win1, symbol, '30');

  // win2's blotter FOLLOWS win1's watchlist — ONE edge, drawn in win2, naming a panel in another
  // window. That the source is offered at all is the cross-window half of the feature: the picker's
  // candidates come from the live window registry, not from win2's own dock. It also retires the
  // hazard this test was originally shaped around (#58, the same-panel-id-across-windows member
  // collision) — an edge names a panel INSTANCE, which is unique workspace-wide by construction.
  await linkPanelTo(win2, 'panel.blotter', 'Watchlist');

  await activate(win2, 'Blotter');
  await expect(orderRow(win2, '[data-sc-panel="panel.blotter"]', symbol)).toBeVisible({
    timeout: 15_000,
  });

  // win1: filter + select the symbol in the watchlist → emit on its own channel (across the shared
  // SharedWorker bus, which is what carries it to the follower in win2).
  await activate(win1, 'Watchlist');
  const watchlist1 = win1.locator('[data-sc-panel="panel.watchlist"]');
  await watchlist1.locator('.sc-filter-row [data-col="symbol"]').fill(symbol);
  const wl1Row = orderRow(win1, '[data-sc-panel="panel.watchlist"]', symbol);
  await expect(wl1Row).toBeVisible({ timeout: 15_000 });
  await wl1Row.locator('[data-col="symbol"]').click();

  // win2 — a different top-level window — highlights the same symbol's order, proving the cross-window
  // fan-out over the shared bus.
  await expect
    .poll(() => highlightedSymbol(win2, '[data-sc-panel="panel.blotter"]'), { timeout: 10_000 })
    .toBe(symbol);

  await win1.close();
  await win2.close();
});
