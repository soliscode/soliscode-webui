import type { Page } from '@playwright/test';

import { MONOLITH_BASE } from './gateway.js';

import { expect, test, openPanels } from './fixtures';

// #298: the finance pack's `finance.depth-ladder`, declared from metadata alone, on the dev harness's
// `book` table served by the single-instrument `book-sim` source (#294). `levels: 5` makes the central
// band ±1 tick, which the simulated market leaves within a few seconds, so a frozen anchor fails.
const LADDER_PANEL = {
  id: 'panel.depth-ladder',
  title: 'Depth ladder (demo)',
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
    config: { levels: 5, tickSize: '', autoCenter: true, volumeColumn: true },
  },
};

test('the finance depth ladder keeps the last price in its central band on a live book', async ({
  page,
  request,
}) => {
  test.setTimeout(60_000);
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [LADDER_PANEL] },
  });
  expect(published.status(), await published.text()).toBe(200);
  try {
    await openLadder(page);
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
});

interface Sample {
  /** The root's `data-state`: only book samples are judged (a resync can pass through empty). */
  readonly state: string | null;
  readonly prices: (string | null)[];
  /** Index of the row marked last, or -1. */
  readonly last: number;
  readonly lastInViewport: boolean;
}

async function openLadder(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.depth-ladder');

  // #299: every ladder pauses re-centering under the pointer, and opening the panel can leave the
  // pointer over it, so this spec (which watches it re-center) moves the pointer to the corner first.
  await page.mouse.move(0, 0);
  const view = page.locator('.sc-pack-view:visible');
  const ladder = view.locator('.sc-fin-dl');
  await expect(ladder).toHaveAttribute('data-state', 'book', { timeout: 20_000 });
  await expect(ladder).not.toHaveAttribute('data-paused', '');
  await expect(page.locator('.sc-panel-problem')).toHaveCount(0);
  await expect(ladder.locator('.sc-fin-dl__message')).toBeHidden();
  await expect(ladder.locator('.sc-fin-dl__caption')).toHaveText(
    /^tick \S+ \(derived\) · Depth ladder for \S+$/
  );
  const rows = ladder.locator('tbody .sc-fin-dl__row');
  await expect(rows).toHaveCount(5);
  // Every row shows a price, and the sizes beside it are numbers or empty.
  const firstRow = await ladder.evaluate((root) =>
    [...root.querySelectorAll('tbody .sc-fin-dl__row')].map((tr) =>
      ['volume', 'bid', 'price', 'ask'].map(
        (c) => tr.querySelector(`.sc-fin-dl__${c}`)?.textContent ?? null
      )
    )
  );
  for (const [volume, bid, price, ask] of firstRow) {
    expect(price).toMatch(/^\d+\.\d+$/);
    for (const size of [volume, bid, ask]) {
      expect(size).toMatch(/^[\d,]*$/);
    }
  }

  // The stylesheet takes effect: every row is exactly the density token's height, and the best bid's
  // size cell is shaded (not transparent).
  const styled = await ladder.evaluate((root) => {
    const token = getComputedStyle(root).getPropertyValue('--sc-fin-dl-row').trim();
    const heights = [...root.querySelectorAll<HTMLElement>('tbody .sc-fin-dl__row')].map(
      (tr) => `${String(tr.getBoundingClientRect().height)}px`
    );
    // The best bid or the best ask: the band keeps the last price near the middle, so at least one
    // of them is among the rows shown.
    const best = root.querySelector(
      'tbody tr[data-best-bid] .sc-fin-dl__bid, tbody tr[data-best-ask] .sc-fin-dl__ask'
    );
    return {
      token,
      heights,
      shading: best === null ? null : getComputedStyle(best).backgroundColor,
    };
  });
  expect(styled.token).toMatch(/^\d+px$/);
  expect(new Set(styled.heights)).toEqual(new Set([styled.token]));
  expect(styled.shading).not.toBeNull();
  expect(styled.shading).not.toBe('rgba(0, 0, 0, 0)');

  // Sampled in ONE evaluate, so the book cannot move between a sample's reads.
  const samples: Sample[] = await ladder.evaluate(async (root) => {
    const out: Sample[] = [];
    const deadline = performance.now() + 8_000;
    while (performance.now() < deadline) {
      const trs = [...root.querySelectorAll<HTMLElement>('tbody .sc-fin-dl__row')];
      const last = trs.findIndex((tr) => tr.hasAttribute('data-last'));
      const box = trs[last]?.getBoundingClientRect();
      out.push({
        state: root.getAttribute('data-state'),
        prices: trs.map((tr) => tr.getAttribute('data-price')),
        last,
        lastInViewport:
          box !== undefined && box.top >= 0 && box.bottom <= window.innerHeight && box.height > 0,
      });
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
    return out;
  });

  const books = samples.filter((s) => s.state === 'book');
  expect(books.length / samples.length).toBeGreaterThanOrEqual(0.9);
  const marked = books.filter((s) => s.last !== -1);
  // None can be observed between one event's callbacks (the old row's mark cleared first); most can.
  expect(marked.length / books.length).toBeGreaterThanOrEqual(0.9);
  for (const sample of marked) {
    // The band for 5 rows is ±1 tick around the middle row (index 2).
    expect(sample.last, sample.prices.join(' ')).toBeGreaterThanOrEqual(1);
    expect(sample.last, sample.prices.join(' ')).toBeLessThanOrEqual(3);
    expect(sample.lastInViewport).toBe(true);
  }
  // The anchor followed the market: the middle row took at least two prices.
  expect(new Set(books.map((s) => s.prices[2])).size).toBeGreaterThanOrEqual(2);
}

// Opt-in (environment-sensitive, as perf.spec.ts): a wheel storm over a 101-level ladder in a viewport
// tall enough to show them, sampling frame durations against #224's budget (under 15% of frames over
// 50 ms). `n` is logged with the numbers; run `perf.spec.ts` on the same machine as the baseline.
test('the depth ladder stays responsive under a wheel storm (PERF=1)', async ({
  page,
  request,
}) => {
  test.skip(process.env.PERF !== '1', 'perf smoke — run with PERF=1');
  test.setTimeout(60_000);
  await page.setViewportSize({ width: 1280, height: 3200 });
  const panel = { ...LADDER_PANEL, view: { ...LADDER_PANEL.view, config: { levels: 101 } } };
  const published = await request.post(`${MONOLITH_BASE}/dev/metadata/extend`, {
    data: { panels: [panel] },
  });
  expect(published.status(), await published.text()).toBe(200);
  try {
    await page.goto('/shell.html');
    await expect(page.getByTestId('state')).toHaveText('connected');
    await openPanels(page, 'panel.depth-ladder');
    const ladder = page.locator('.sc-pack-view:visible .sc-fin-dl');
    await expect(ladder).toHaveAttribute('data-state', 'book', { timeout: 20_000 });
    const box = await ladder.boundingBox();
    if (box === null) throw new Error('no ladder box');
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2);
    const sampling = page.evaluate(
      () =>
        new Promise<{ frames: number; long: number; maxMs: number }>((resolve) => {
          const durations: number[] = [];
          const start = performance.now();
          let last = start;
          const tick = (): void => {
            const now = performance.now();
            durations.push(now - last);
            last = now;
            if (now - start < 3_000) {
              requestAnimationFrame(tick);
            } else {
              resolve({
                frames: durations.length,
                long: durations.filter((d) => d > 50).length,
                maxMs: durations.reduce((m, d) => Math.max(m, d), 0),
              });
            }
          };
          requestAnimationFrame(tick);
        })
    );
    for (let i = 0; i < 120; i++) {
      await page.mouse.wheel(0, i % 40 < 20 ? -60 : 60);
    }
    const result = await sampling;
    const n = await ladder.locator('tbody .sc-fin-dl__row').count();
    console.log(
      `[perf ladder] n=${String(n)} frames=${String(result.frames)} long(>50ms)=${String(result.long)} max=${result.maxMs.toFixed(1)}ms`
    );
    expect(result.frames).toBeGreaterThan(30);
    expect(result.long / result.frames).toBeLessThan(0.15);
  } finally {
    await request.post(`${MONOLITH_BASE}/dev/metadata/reset`);
  }
});
