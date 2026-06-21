import { expect, test } from '@playwright/test';

// Long-frame perf smoke (grid.md Performance notes / doc 14 L1-L3). Drives a scroll storm over the live,
// streaming prices grid and samples frame durations, asserting the main thread stays responsive (few
// long frames). Opt-in like the server's @Tag("spike") load tests — excluded from the default gate
// because frame timing is environment-sensitive; run with `PERF=1 pnpm exec playwright test e2e/perf`.
test('grid stays responsive (few long frames) under a scroll storm while streaming', async ({ page }) => {
  test.skip(!process.env.PERF, 'perf smoke — run with PERF=1');
  test.setTimeout(60_000);

  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await page.locator('[data-view="view.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await page.locator('.sc-search-input').fill('');
  await page.locator('.sc-filter-row [data-col="symbol"]').fill('');
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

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
  // Generous budget (the imperative data plane should keep the main thread well clear of this): under a
  // scroll storm + live stream, fewer than 15% of frames exceed 50 ms.
  expect(result.frames).toBeGreaterThan(30); // sanity: the sampler actually ran
  expect(result.long / result.frames).toBeLessThan(0.15);
});
