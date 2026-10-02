import { expect, test, openPanels } from './fixtures';

// Long-frame perf smoke (grid.md Performance notes / doc 14 L1-L3). Drives a scroll storm over the live,
// streaming prices grid and samples frame durations, asserting the main thread stays responsive (few
// long frames). Opt-in like the server's @Tag("spike") load tests — excluded from the default gate
// because frame timing is environment-sensitive; run with `PERF=1 pnpm exec playwright test e2e/perf`.
test('grid stays responsive (few long frames) under a scroll storm while streaming', async ({
  page,
}) => {
  test.skip(process.env.PERF !== '1', 'perf smoke — run with PERF=1');
  test.setTimeout(60_000);

  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  // Normalize any persisted filter so the top rows (SIM0000x) are the loaded window. A persisted
  // SEARCH needs no clearing: since #223 the box is collapsed, and a restored search REVEALS it — so
  // a hidden box is the assertion that no search is narrowing these rows, which is stronger than the
  // blind `fill('')` this replaces.
  await expect(page.locator('.sc-search')).toBeHidden();
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  // Liveness: confirm the grid is actually streaming before sampling, else the frame numbers are
  // meaningless (an idle grid trivially has no long frames). The price cell must change.
  const priceCell = page.locator('.sc-row[data-key="SIM00000"] [data-col="price"]');
  const beforePrice = await priceCell.textContent();
  await expect(priceCell).not.toHaveText(beforePrice ?? '', { timeout: 5_000 });

  // Sample rAF frame durations for ~3s while continuously scrolling the body (forces re-render +
  // viewport churn) as the simulator streams deltas underneath.
  const result = await page.evaluate(
    () =>
      new Promise<{ frames: number; long: number; maxMs: number }>((resolve) => {
        const body = document.querySelector<HTMLElement>('.sc-grid-body');
        const durations: number[] = [];
        const start = performance.now();
        let last = start;
        let offset = 0;
        const tick = (): void => {
          const now = performance.now();
          durations.push(now - last);
          last = now;
          if (body) {
            offset = (offset + 200) % 100_000;
            body.scrollTop = offset;
          }
          if (now - start < 3_000) {
            requestAnimationFrame(tick);
          } else {
            const long = durations.filter((d) => d > 50).length;
            const maxMs = durations.reduce((m, d) => Math.max(m, d), 0);
            resolve({ frames: durations.length, long, maxMs });
          }
        };
        requestAnimationFrame(tick);
      })
  );

  // eslint-disable-next-line no-console
  console.log(
    `[perf] frames=${String(result.frames)} long(>50ms)=${String(result.long)} max=${result.maxMs.toFixed(1)}ms`
  );
  // COARSE responsiveness smoke (not L3 p95 / 60 fps proof — frame timing is environment-sensitive, so
  // this is opt-in): catches gross main-thread stalls. Under a scroll storm + live stream, fewer than
  // 15% of frames exceed 50 ms. Precise freshness/input-latency percentiles are a fleet-metrics concern
  // (client.freshness, doc 10), not an assertion here.
  expect(result.frames).toBeGreaterThan(30); // sanity: the sampler actually ran (>~10 fps over 3s)
  expect(result.long / result.frames).toBeLessThan(0.15);
});
