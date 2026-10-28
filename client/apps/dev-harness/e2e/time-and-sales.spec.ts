import type { Page } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// #297: the finance pack's `finance.time-and-sales`, declared from metadata alone, on the dev harness's
// `trades` table: the `book-sim` source's second projection (#294), so trades keep arriving.
const TAPE_PANEL = {
  id: 'panel.time-and-sales',
  title: 'Time and sales (demo)',
  view: {
    type: 'finance.time-and-sales',
    table: 'trades',
    bind: {
      sequence: 'tradeId',
      time: 'time',
      price: 'price',
      size: 'size',
      symbol: 'symbol',
      side: 'side',
    },
    config: { rows: 20, largeSize: 0, symbolColumn: true },
  },
};

test('the finance time and sales tape shows live trades from metadata, newest at the top', async ({
  page,
  request,
}) => {
  test.setTimeout(45_000);
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [TAPE_PANEL] },
  });
  expect(published.status(), await published.text()).toBe(200);
  try {
    await openTape(page);
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
});

async function openTape(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.time-and-sales');

  const view = page.locator('.sc-pack-view:visible');
  const tape = view.locator('.sc-fin-ts');
  await expect(tape).toHaveAttribute('data-state', 'tape', { timeout: 20_000 });
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);
  const rows = tape.locator('.sc-fin-ts__row');
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(1);

  // ONE read of the order (the tape moves between reads): the tradeId order, strictly newest first.
  const order = async (): Promise<{ sequences: number[] }> =>
    tape.evaluate((root) => {
      const trs = [...root.querySelectorAll<HTMLElement>('.sc-fin-ts__row')];
      return {
        sequences: trs.map((tr) => Number(tr.dataset['sequence'])),
      };
    });
  const first = await order();
  expect(first.sequences.length).toBeLessThanOrEqual(20); // the `rows` option caps it
  for (let i = 1; i < first.sequences.length; i++) {
    expect(first.sequences[i], `row ${String(i)}`).toBeLessThan(first.sequences[i - 1] ?? 0);
  }
  // Each row shows a time, a price and a size.
  const cells = await tape.evaluate((root) => {
    const tr = root.querySelector('.sc-fin-ts__row');
    return ['time', 'price', 'size'].map(
      (c) => tr?.querySelector(`.sc-fin-ts__${c}`)?.textContent ?? ''
    );
  });
  expect(cells[0]).toMatch(/^\d\d:\d\d:\d\d\.\d\d\d$/);
  expect(cells[1]).toMatch(/^\d+\.\d\d$/);
  expect(cells[2]).toMatch(/^[\d,]+$/);

  // New trades arrive at the TOP: a later read has a higher top sequence, and the earlier top trade, if
  // still shown, is further down.
  await expect
    .poll(async () => (await order()).sequences[0] ?? 0, { timeout: 20_000 })
    .toBeGreaterThan(first.sequences[0] ?? 0);
  const later = await order();
  // Compare TRADES, not keys: a ring key (symbol#slot) is reused by a newer trade about once a second
  // on this source (stand-in review), so the earlier top trade is found by its sequence.
  const movedTo = later.sequences.indexOf(first.sequences[0] ?? -1);
  if (movedTo !== -1) {
    expect(movedTo).toBeGreaterThan(0);
  }
  for (let i = 1; i < later.sequences.length; i++) {
    expect(later.sequences[i]).toBeLessThan(later.sequences[i - 1] ?? 0);
  }
}
