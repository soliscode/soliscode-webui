import { expect, test, linkPanelTo, openPanels } from './fixtures';

// #43 acceptance, in its ADR-0031 form: a panel linked DIRECTLY to another follows its selection.
// Selecting a symbol in the watchlist broadcasts an fdc3.instrument context on the watchlist's OWN
// channel; the prices panel, which joined that channel when the user linked it, reacts with the
// `highlight` consume reaction and selects the same row — the full chain (grid selection → emit →
// worker bus fan-out → consume → applyLink) end-to-end. Both panels declare linking, so they stay
// mounted while hidden (keep-alive) and the consumer reacts off-screen.
test('a linked panel follows its source: select a symbol in one → the other highlights it', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open both prices panels (Watchlist becomes the active tab; Prices stays mounted behind it).
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  // Prices FOLLOWS Watchlist — one directed edge drawn from the sink's own header, which is the
  // whole user-facing change: no colour to remember, and the relation reads off the panel holding it.
  const pricesTab = page.locator('.sc-panel-tab', { hasText: 'Prices' });
  await linkPanelTo(page, 'panel.prices', 'Watchlist');

  // The tab says what it follows, in its accessible name rather than in a colour.
  await expect(pricesTab.locator('.sc-link-indicator')).toHaveAccessibleName('Follows Watchlist');

  // Back to the Watchlist to make the selection: linking brings the SINK's tab forward (its header
  // is where the control lives), and the source is a sibling tab in the same group.
  await page
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.dv-default-tab-content')
    .click();

  // Select the first row in the Watchlist and capture its symbol (a user selection → emit).
  const watchlist = page.locator('[data-sc-panel="panel.watchlist"]');
  await expect
    .poll(() => watchlist.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);
  const watchlistCell = watchlist
    .locator('.sc-grid-body .sc-row')
    .first()
    .locator('[data-col="symbol"]');
  const symbol = (await watchlistCell.textContent())?.trim() ?? '';
  expect(symbol).not.toBe('');
  await watchlistCell.click();

  // Switch to Prices: it consumed the broadcast while hidden (keep-alive) and now shows the SAME symbol
  // selected — the highlight reaction, end-to-end across the worker bus.
  await pricesTab.getByText('Prices', { exact: true }).click();
  const prices = page.locator('[data-sc-panel="panel.prices"]');
  await expect
    .poll(
      async () => {
        const selected = prices.locator('.sc-row.sc-selected [data-col="symbol"]');
        return (await selected.count()) > 0
          ? ((await selected.first().textContent())?.trim() ?? undefined)
          : undefined;
      },
      { timeout: 10_000 }
    )
    .toBe(symbol);
});

// #43 acceptance (the full AC): linking spans top-level windows. Two pages in one browser context
// share the SharedWorker (and thus the link bus); a user selection in one window's watchlist
// re-points a prices panel in the OTHER window. Different panel ids per window so the bus members
// cannot collide on a shared id — the invariant that makes an edge name an INSTANCE.
test('cross-window: link across windows, select in one → the other re-points', async ({
  context,
}) => {
  const win1 = await context.newPage();
  const win2 = await context.newPage();
  for (const win of [win1, win2]) {
    await win.goto('/shell.html');
    await expect(win.getByTestId('state')).toHaveText('connected');
  }

  // Window 1 hosts the Watchlist (emits); window 2 hosts the Prices panel (consumes → highlight).
  await openPanels(win1, 'panel.watchlist');
  await openPanels(win2, 'panel.prices');

  // Link window 2's Prices to window 1's Watchlist. The candidate list is fed by the live window
  // registry, so a panel in ANOTHER window is offered by name — which is the cross-window half of the
  // feature, and the reason an edge names an instance rather than a (window, panel) pair.
  await linkPanelTo(win2, 'panel.prices', 'Watchlist');

  // Select a symbol in window 1's Watchlist.
  const watchlist = win1.locator('[data-sc-panel="panel.watchlist"]');
  await expect
    .poll(() => watchlist.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(0);
  const cell = watchlist.locator('.sc-grid-body .sc-row').first().locator('[data-col="symbol"]');
  const symbol = (await cell.textContent())?.trim() ?? '';
  expect(symbol).not.toBe('');
  await cell.click();

  // Window 2's Prices panel — a different top-level window — highlights the same symbol, proving the
  // broadcast fanned out across the SharedWorker bus to the other window.
  const prices = win2.locator('[data-sc-panel="panel.prices"]');
  await expect
    .poll(
      async () => {
        const selected = prices.locator('.sc-row.sc-selected [data-col="symbol"]');
        return (await selected.count()) > 0
          ? ((await selected.first().textContent())?.trim() ?? undefined)
          : undefined;
      },
      { timeout: 10_000 }
    )
    .toBe(symbol);

  await win1.close();
  await win2.close();
});

// The unlink control (ADR-0031): "Unlink" cuts EVERY edge touching a panel — the sources it follows
// and the panels following it — so the panel is genuinely inert rather than still driving others.
// Driven here rather than in a unit test because this is the only place the control genuinely
// renders: the panel header's action strip needs a real layout to measure against.
test('Unlink cuts the links in BOTH directions, from the overflow menu', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  // Prices follows Watchlist…
  await linkPanelTo(page, 'panel.prices', 'Watchlist');
  const pricesTab = page.locator('.sc-panel-tab', { hasText: 'Prices' });
  await expect(pricesTab.locator('.sc-link-indicator')).toHaveAccessibleName('Follows Watchlist');

  // …and Unlink is where the request asked for it: in the header's overflow, not pinned.
  const unlinkPrices = async (): Promise<void> => {
    // Bring Prices forward first: its header is mounted while inactive (linked panels are
    // keep-alive) but sits behind the active tab, so a click cannot reach it. A user reaching for a
    // panel's own control brings that panel forward anyway.
    await pricesTab.locator('.dv-default-tab-content').click();
    await page.locator('[data-panel-header="panel.prices"]').waitFor();
    await page
      .locator('[data-panel-header="panel.prices"] [data-action="panel-header-overflow"]')
      .click();
    const menu = page.locator('[data-action-overflow] [role="menu"]').first();
    await expect(menu).toBeVisible();
    await menu.getByRole('menuitem', { name: 'Unlink' }).click();
  };

  // Prove the link is LIVE first, so the assertion after the cut is about a state that must MOVE
  // rather than one that must be absent — "nothing is selected after a wait" passes for any
  // propagation slower than the wait, whether or not the cut worked.
  const watchlist = page.locator('[data-sc-panel="panel.watchlist"]');
  const prices = page.locator('[data-sc-panel="panel.prices"]');
  const selectedSymbol = async (): Promise<string | undefined> => {
    const cell = prices.locator('.sc-row.sc-selected [data-col="symbol"]');
    return (await cell.count()) > 0
      ? ((await cell.first().textContent())?.trim() ?? '')
      : undefined;
  };
  await page
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.dv-default-tab-content')
    .click();
  await expect
    .poll(() => watchlist.locator('.sc-grid-body .sc-row').count(), { timeout: 15_000 })
    .toBeGreaterThan(1);
  const rows = watchlist.locator('.sc-grid-body .sc-row');
  const firstSymbol = (await rows.nth(0).locator('[data-col="symbol"]').textContent())?.trim();
  const secondSymbol = (await rows.nth(1).locator('[data-col="symbol"]').textContent())?.trim();
  expect(firstSymbol).not.toBe(secondSymbol);

  await rows.nth(0).locator('[data-col="symbol"]').click();
  await expect.poll(selectedSymbol, { timeout: 10_000 }).toBe(firstSymbol);

  await unlinkPrices();

  // The indicator is gone: absence IS the unlinked state, so there is nothing left to read.
  await expect(pricesTab.locator('.sc-link-indicator')).toHaveCount(0);

  // And the panel does not follow the next selection — it still shows the FIRST symbol. (Back to the
  // Watchlist tab: unlinking brought Prices forward, and its sibling's rows are only clickable when
  // its own tab is active.)
  await page
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.dv-default-tab-content')
    .click();
  await rows.nth(1).locator('[data-col="symbol"]').click();
  await page.waitForTimeout(2_000); // the same budget the live case needed, and then some
  expect(await selectedSymbol()).toBe(firstSymbol);
});

test('the by-name list disables a source this sink cannot use, and says which kind of cannot', async ({
  page,
}) => {
  // The list half of ADR-0032 §4's intersection, and the counterpart to `pick-mode.spec.ts`'s
  // refusal: the two surfaces must reach the SAME verdict, so each is pinned where it renders.
  //
  // Both inert reasons appear at once, from one sink, which is what makes this an intersection test
  // rather than an "is it disabled" test. `Tree` is a table — since ADR-0032 it emits a framework
  // panel event, so it is NOT silent; it emits nothing `Prices` consumes. `Candle + Volume` is
  // chart-only and emits nothing at all. A predicate that ignored the sink would enable Tree; one
  // that counted any emit would enable both.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.tree', 'panel.candle-chart', 'panel.watchlist');

  const pricesTab = page.locator('.sc-panel-tab', { hasText: 'Prices' });
  await pricesTab.locator('.dv-default-tab-content').click();
  await page
    .locator('[data-panel-header="panel.prices"] [data-action="panel-header-overflow"]')
    .first()
    .click();
  await page.locator('[data-submenu="Link to panel by name"]').click();

  const item = (name: string) => page.getByRole('menuitem', { name, exact: false }).first();
  await expect(item('Tree (emits nothing this panel consumes)')).toBeVisible({ timeout: 15_000 });
  await expect(item('Candle + Volume (demo) (emits nothing to follow)')).toBeVisible();
  // …and the one that CAN help is offered plainly. Without this the suite would pass against a list
  // that disabled everything, which is the other way to get the reasons right and the feature wrong.
  await expect(item('Watchlist')).toBeVisible();
  await expect(page.getByRole('menuitem', { name: /^Watchlist \(/ })).toHaveCount(0);
});
