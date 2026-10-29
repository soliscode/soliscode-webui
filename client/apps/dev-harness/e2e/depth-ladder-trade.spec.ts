import type { APIRequestContext, Locator, Page } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// #299 (ADR-0048): the depth ladder's click to trade, mapped from metadata alone onto the harness's
// `cmd.limitOrder` (served by `book-sim`, which acks any command but `cmd.order`), and the owner's
// rule that re-centering stops while the pointer is over the ladder.
const mapping = (side: 'BUY' | 'SELL') => ({
  command: 'cmd.limitOrder',
  bind: {
    symbol: 'intent.symbol',
    price: 'intent.price',
    qty: 'intent.quantity',
    side: `'${side}'`,
  },
});
const panel = (levels: number, autoCenter = true) => ({
  id: 'panel.depth-ladder-trade',
  title: 'Depth ladder (trade)',
  view: {
    type: 'finance.depth-ladder',
    table: 'book',
    bind: {
      symbol: 'symbol',
      price: 'price',
      bidSize: 'bidSize',
      askSize: 'askSize',
      volume: 'volume',
      last: 'last',
    },
    config: { levels, quantity: '2', autoCenter },
    commands: { buy: mapping('BUY'), sell: mapping('SELL') },
  },
});

async function open(page: Page): Promise<Locator> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.depth-ladder-trade');
  await page.mouse.move(0, 0);
  const ladder = page.locator('.sc-pack-view:visible .sc-fin-dl');
  await expect(ladder).toHaveAttribute('data-state', 'book', { timeout: 20_000 });
  return ladder;
}

async function published(
  request: APIRequestContext,
  levels: number,
  run: () => Promise<void>,
  autoCenter = true
): Promise<void> {
  const res = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [panel(levels, autoCenter)] },
  });
  expect(res.status(), await res.text()).toBe(200);
  try {
    await run();
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
}

test('a click on a bid cell buys at that row’s price, and the bar reports the outcome', async ({
  page,
  request,
}) => {
  test.setTimeout(60_000);
  await published(request, 25, async () => {
    const ladder = await open(page);
    await expect(ladder.locator('.sc-fin-dl__qty')).toHaveValue('2');
    const row = ladder.locator('tbody .sc-fin-dl__row').nth(12);
    const bid = row.locator('td[data-trade="buy"]');
    await bid.hover();
    await expect(ladder).toHaveAttribute('data-paused', '');
    // Past the backstop's window: the pointer rests, so nothing re-centers under it.
    await page.waitForTimeout(700);
    const price = await row.getAttribute('data-price');
    expect(price).toMatch(/^\d+\.\d+$/);
    await bid.click();
    await expect(ladder.locator('.sc-fin-dl__status')).toHaveText(
      `Buy 2 @ ${String(price)}: done`,
      { timeout: 10_000 }
    );
    await expect(ladder).toHaveAttribute('data-outcome', 'done');
  });
});

test('re-centering stops while the pointer rests over the ladder, and resumes after it leaves', async ({
  page,
  request,
}) => {
  test.setTimeout(90_000);
  // `levels: 5`: a band of ±1 tick, which the harness market leaves within seconds (the unpaused
  // spec, depth-ladder.spec.ts, sees the middle row take at least two prices in 8 s).
  await published(request, 5, async () => {
    const ladder = await open(page);
    const middle = ladder.locator('tbody .sc-fin-dl__row').nth(2);
    const sample = (): Promise<(string | null)[]> =>
      ladder.evaluate(async (root) => {
        const out: (string | null)[] = [];
        const deadline = performance.now() + 8_000;
        while (performance.now() < deadline) {
          if (root.getAttribute('data-state') === 'book') {
            out.push(
              root.querySelectorAll('tbody .sc-fin-dl__row')[2]?.getAttribute('data-price') ?? null
            );
          }
          await new Promise((resolve) => setTimeout(resolve, 100));
        }
        return out;
      });
    await middle.locator('.sc-fin-dl__price').hover();
    await expect(ladder).toHaveAttribute('data-paused', '');
    const paused = await sample();
    expect(paused.length).toBeGreaterThan(40);
    expect(new Set(paused).size).toBe(1);

    await page.mouse.move(0, 0);
    await expect(ladder).not.toHaveAttribute('data-paused', '');
    const resumed = await sample();
    expect(new Set(resumed).size).toBeGreaterThanOrEqual(2);
  });
});

test.describe('on a touch screen (round 6: the pointer leaves BEFORE the click)', () => {
  test.use({ hasTouch: true });

  test('a tap on a bid cell trades', async ({ page, request }) => {
    test.setTimeout(60_000);
    // Auto-center off: a tap has no hover to pause re-centering before it lands, so the ladder is
    // kept still and the tap waits out the backstop's window of the first paint.
    await published(
      request,
      25,
      async () => {
        const ladder = await open(page);
        const row = ladder.locator('tbody .sc-fin-dl__row').nth(12);
        await page.waitForTimeout(700);
        const price = await row.getAttribute('data-price');
        expect(price).toMatch(/^\d+\.\d+$/);
        await row.locator('td[data-trade="buy"]').tap();
        await expect(ladder.locator('.sc-fin-dl__status')).toHaveText(
          `Buy 2 @ ${String(price)}: done`,
          { timeout: 10_000 }
        );
      },
      false
    );
  });
});
