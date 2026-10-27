import type { Page } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// #295: the finance pack's `finance.order-book`, declared from metadata alone (type, table, bind,
// config). The pack is installed into webui.packs.dir by tools/e2e-monolith.sh and loaded through
// /packs; the panel reaches the document through the dev-only extend endpoint, because a bundled
// document never names a pack type (ADR-0046 D5). It binds the dev harness's `book` table, served by
// the single-instrument `book-sim` source (#294), so the unlinked panel draws that one book: the
// shared draw rule passes (one symbol, the whole subscription, both sides).
const BOOK_PANEL = {
  id: 'panel.order-book',
  title: 'Order book (demo)',
  view: {
    type: 'finance.order-book',
    table: 'book',
    bind: {
      symbol: 'symbol',
      price: 'price',
      bidSize: 'bidSize',
      askSize: 'askSize',
      bidOrders: 'bidOrders',
      askOrders: 'askOrders',
    },
    config: { levels: 5, sizeBar: 'cumulative' },
  },
};

test('the finance order book draws a live single-instrument book from metadata', async ({
  page,
  request,
}) => {
  test.setTimeout(45_000);
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [BOOK_PANEL] },
  });
  expect(published.status(), await published.text()).toBe(200);
  try {
    await openBook(page);
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
});

async function openBook(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.order-book');

  const view = page.locator('.sc-pack-view:visible');
  const book = view.locator('.sc-fin-ob');
  await expect(book).toHaveAttribute('data-state', 'book', { timeout: 20_000 });
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);

  // The `levels` option caps each side at 5; both sides have levels; the spread is a positive price.
  const levels = book.locator('.sc-fin-ob__level');
  await expect.poll(() => levels.count()).toBe(5);
  await expect(book.locator('.sc-fin-ob__price--bid')).toHaveCount(5);
  await expect(book.locator('.sc-fin-ob__price--ask')).toHaveCount(5);
  await expect(book.locator('.sc-fin-ob__spread')).toHaveText(/^Spread 0\.\d\d$/);
  const best = async (side: 'bid' | 'ask'): Promise<number> =>
    Number(await book.locator(`.sc-fin-ob__price--${side}`).first().textContent());
  expect(await best('ask')).toBeGreaterThan(await best('bid'));

  // Live: more than one paint, and the book's content changes.
  const paints = async (): Promise<number> =>
    Number((await view.getAttribute('data-sc-paints')) ?? '0');
  await expect.poll(paints, { timeout: 20_000 }).toBeGreaterThan(1);
  const snapshot = (): Promise<string> => book.innerText();
  const before = await snapshot();
  await expect.poll(snapshot, { timeout: 20_000 }).not.toBe(before);

  // The keyboard reaches a level and selects it.
  const bestBid = book.locator('.sc-fin-ob__price--bid').first();
  await bestBid.focus();
  await page.keyboard.press('Enter');
  await expect(book.locator('.sc-fin-ob__price--bid[aria-pressed="true"]')).toHaveCount(1);
}
