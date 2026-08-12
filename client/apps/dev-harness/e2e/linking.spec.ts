import { expect, test, openPanels } from './fixtures';

// #43 acceptance (ADR-0016): panels joined to the same link channel follow each other's selection.
// Selecting a symbol in one prices panel broadcasts an fdc3.instrument context; another prices panel on
// the same channel reacts with the `highlight` consume reaction and selects the same row — proving the
// full chain (grid selection → emit → worker bus fan-out → consume → applyLink) end-to-end. The panels
// declare linking, so both stay mounted while hidden (keep-alive) and the consumer reacts off-screen.
test('linked panels follow selection: select a symbol in one → the other highlights it', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Open both prices panels (Watchlist becomes the active tab; Prices stays mounted behind it).
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  // Join BOTH panels to the red channel via each tab's link picker (every tab shows in the bar, even
  // when its content is the inactive tab).
  const watchlistTab = page.locator('.sc-panel-tab', { hasText: 'Watchlist' });
  const pricesTab = page.locator('.sc-panel-tab', { hasText: 'Prices' });

  // #120 hit-target pin: the dot face must route clicks to the select beneath it. selectOption
  // never clicks (it sets the value programmatically), so this is the one REAL guard that
  // clicking the visible dot opens the channel dropdown: the point at the dot's centre must
  // resolve to the select element.
  const dotHitsSelect = await watchlistTab.locator('.sc-link-dot').evaluate((dot) => {
    const rect = dot.getBoundingClientRect();
    const hit = document.elementFromPoint(rect.x + rect.width / 2, rect.y + rect.height / 2);
    return hit?.classList.contains('sc-link-select') ?? false;
  });
  expect(dotHitsSelect).toBe(true);

  await watchlistTab.locator('.sc-link-select').selectOption('red');
  await pricesTab.locator('.sc-link-select').selectOption('red');

  // Select the first row in the active Watchlist and capture its symbol (a user selection → emit).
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

// #43 acceptance (the full AC): linking spans top-level windows. Two pages in one browser context share
// the SharedWorker (and thus the link bus); a user selection in one window's watchlist re-points a
// prices panel in the OTHER window. Different panel ids per window (watchlist vs prices) so the bus
// members don't collide on a shared id.
test('cross-window: join red in two windows, select in one → the other re-points', async ({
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

  // Join both to the red channel (one per window) via their tab link pickers.
  await win1
    .locator('.sc-panel-tab', { hasText: 'Watchlist' })
    .locator('.sc-link-select')
    .selectOption('red');
  await win2
    .locator('.sc-panel-tab', { hasText: 'Prices' })
    .locator('.sc-link-select')
    .selectOption('red');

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
