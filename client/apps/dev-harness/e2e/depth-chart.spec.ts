import type { Page } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// #296: the finance pack's `finance.depth-chart`, declared from metadata alone (type, table, bind,
// config), on the dev harness's `book` table served by the single-instrument `book-sim` source (#294),
// as the order book's spec does. The panel reaches the document through the dev-only extend endpoint,
// because a bundled document never names a pack type (ADR-0046 D5).
const DEPTH_PANEL = {
  id: 'panel.depth-chart',
  title: 'Depth chart (demo)',
  view: {
    type: 'finance.depth-chart',
    table: 'book',
    bind: { symbol: 'symbol', price: 'price', bidSize: 'bidSize', askSize: 'askSize' },
    config: { range: 'levels', levels: 20, midLine: true },
  },
};

test('the finance depth chart draws a live single-instrument book from metadata', async ({
  page,
  request,
}) => {
  test.setTimeout(45_000);
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [DEPTH_PANEL] },
  });
  expect(published.status(), await published.text()).toBe(200);
  try {
    await openDepth(page);
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
});

const LABEL =
  /^Depth chart for (\S+): best bid (\S+), best ask (\S+), (\d+) bid levels, (\d+) ask levels$/;

async function openDepth(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.depth-chart');

  const view = page.locator('.sc-pack-view:visible');
  const root = view.locator('.sc-fin-dc');
  await expect(root).toHaveAttribute('data-state', 'book', { timeout: 20_000 });
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);
  await expect(root.locator('.sc-fin-dc__message')).toBeHidden();

  // ECharts drew into the chart host: a sized canvas.
  const canvas = root.locator('.sc-fin-dc__chart canvas').first();
  await expect(canvas).toBeVisible();
  const box = await canvas.boundingBox();
  expect(box?.width ?? 0).toBeGreaterThan(50);
  expect(box?.height ?? 0).toBeGreaterThan(50);
  // Nothing covers the chart: the topmost element at its centre is inside the chart host, so the
  // pointer reaches it. (A guard against a stacking change: the empty message once stayed displayed,
  // but under ECharts' positioned container, so this passed; `toBeHidden` above pins that fix.)
  const onTop = await root.evaluate((el) => {
    const host = el.querySelector('.sc-fin-dc__chart');
    const r = host?.getBoundingClientRect();
    const hit = r && document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
    return hit instanceof Node && host?.contains(hit) === true;
  });
  expect(onTop).toBe(true);

  // Hovering shows the axis tooltip: over the bid side (a quarter in from the left), ECharts renders
  // its tooltip into the chart host, naming the series.
  if (box) {
    await page.mouse.move(box.x + box.width / 4, box.y + box.height / 2);
    await expect(root.locator('.sc-fin-dc__chart')).toContainText(/Bids/, { timeout: 5_000 });
    await page.mouse.move(0, 0);
  }

  // The label summarises the book: both sides have levels, and the best ask is above the best bid.
  const host = root.locator('.sc-fin-dc__chart');
  const label = (await host.getAttribute('aria-label')) ?? '';
  const match = LABEL.exec(label);
  expect(match, label).not.toBeNull();
  const [, , bid, ask, bids, asks] = match ?? [];
  expect(Number(ask)).toBeGreaterThan(Number(bid));
  expect(Number(bids)).toBeGreaterThan(0);
  expect(Number(asks)).toBeGreaterThan(0);

  // Live: the panel keeps painting (a paint is scheduled only by a data, setting or theme change), and
  // the book stays drawable while it moves. The label holds only best prices and level counts, which
  // can stay put for a while, so a change in it is not required.
  const paints = async (): Promise<number> =>
    Number((await view.getAttribute('data-sc-paints')) ?? '0');
  const first = await paints();
  await expect.poll(paints, { timeout: 20_000 }).toBeGreaterThan(first + 2);
  await expect(root).toHaveAttribute('data-state', 'book');
  expect(LABEL.test((await host.getAttribute('aria-label')) ?? '')).toBe(true);
}
