import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// demo-system slice-1 acceptance (#114): the processes panel, end-to-end against the live monolith
// under the `demo-system` profile — the framework rendering demo-system.json with the OSHI source
// feeding the `processes` table (demo-system-app.md). The grid is a POOLED virtualizer: after a
// re-sort, DOM order is recycle order, not visual order — row order must be read via
// `aria-rowindex`, and sort assertions pin to a single evaluate() snapshot or the stable `pid`
// ordering, never across sample ticks (cpuPercent re-orders every second by design).

const PANEL = '[data-sc-panel="panel.processes"]';

/** Boot the shell to a connected, rendered state with the Processes panel open (first-run default). */
async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator('.sc-panel-tab', { hasText: 'Processes' })).toBeVisible({
    timeout: 15_000,
  });
}

/**
 * The visible cpuPercent values in VISUAL order — one synchronous evaluate() (a true single-frame
 * snapshot), ordered by each row's aria-rowindex rather than DOM order (the pool recycles rows
 * LIFO, so DOM order is arbitrary after any re-sort).
 *
 * `[data-key]` is what makes a row LIVE, and it is load-bearing (#166). A pooled row is
 * `display: none` and bound to nothing, and until #166 it kept the `aria-rowindex` it last held —
 * so this query returned ~18 real rows followed by ~32 retired ones still showing whatever they
 * displayed before, and the sort assertion below failed on about a quarter of runs against rows
 * that were not on screen. The grid now drops the index on recycle, so filtering by `aria-rowindex`
 * alone would be correct again; this asks for what it actually means instead, because depending on
 * the ABSENCE of an attribute is how the first version got it wrong.
 */
async function cpuByVisualOrder(page: Page): Promise<number[]> {
  return page.locator(PANEL).evaluate((panel) =>
    Array.from(panel.querySelectorAll('.sc-row[data-key][aria-rowindex]'))
      .map((row) => ({
        index: Number(row.getAttribute('aria-rowindex')),
        cpu: Number.parseFloat(
          row.querySelector('.sc-cell[data-col="cpuPercent"]')?.textContent ?? ''
        ),
      }))
      .filter((entry) => Number.isFinite(entry.index) && Number.isFinite(entry.cpu))
      .sort((a, b) => a.index - b.index)
      .map((entry) => entry.cpu)
  );
}

test('the processes grid renders live host rows with the declared columns', async ({ page }) => {
  await boot(page);

  // Real host processes: the grid has rows with numeric pids. The HEADER cell shares the
  // data-col hook and holds the label, not a number — filter, don't fail, on non-numeric cells.
  //
  // Scoped to `.sc-row[data-key]`, i.e. LIVE rows (#166). Retired pool rows keep their cells and
  // their text; they would only have inflated the pid count below, but the `.first()` after it is a latent
  // flake without it — the first DOM match can be a retired row, which is `display: none` and so
  // never becomes visible. Same family as the sort defect, one query away from being the same bug.
  const LIVE = `${PANEL} .sc-row[data-key]`;
  await expect(page.locator(LIVE).first()).toBeVisible({ timeout: 15_000 });
  const pids = (await page.locator(`${LIVE} .sc-cell[data-col="pid"]`).allTextContents())
    .map((text) => Number.parseInt(text, 10))
    .filter((pid) => Number.isFinite(pid));
  expect(pids.length).toBeGreaterThan(0);
  await expect(
    page.locator(`${LIVE} .sc-cell[data-col="name"]`, { hasText: /./ }).first()
  ).toBeVisible();
});

test('rows update across a sample tick (cpuPercent stream is live)', async ({ page }) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row[data-key]`).first()).toBeVisible({ timeout: 15_000 });

  // The server java process (and the sampler itself) burn CPU, so within a few 1s ticks at least
  // one visible cpuPercent value changes. Poll one-frame snapshots rather than racing a timer.
  const before = await cpuByVisualOrder(page);
  await expect
    .poll(async () => JSON.stringify(await cpuByVisualOrder(page)), { timeout: 15_000 })
    .not.toBe(JSON.stringify(before));
});

test('the declared default sort (cpuPercent desc) holds within a rendered frame', async ({
  page,
}) => {
  await boot(page);
  await expect(page.locator(`${PANEL} .sc-row[data-key]`).first()).toBeVisible({ timeout: 15_000 });

  const sortedDesc = (values: number[]): boolean =>
    values.every((value, i) => i === 0 || (values[i - 1] ?? 0) >= value);

  // Asserted directly, on every one of several consecutive frames. The earlier version fell back to
  // a 10-second poll for "the razor's edge where the read lands between a data apply and its
  // re-sort" — a race that does not exist: the evaluate() snapshot is synchronous, and the live rows
  // measured sorted in every sample taken. What the poll actually did was give the real defect
  // (#166: retired pool rows keeping a stale `aria-rowindex`) ten seconds to go away, which it never
  // did, so the failures took the full timeout and read as flakiness. A guard invented for a
  // hypothetical race is worse than none — it made the true failure look like a slow one.
  for (let frame = 0; frame < 5; frame++) {
    const values = await cpuByVisualOrder(page);
    expect(values.length).toBeGreaterThan(0);
    // A window of identical values is sorted in BOTH directions, so it proves nothing — and it is
    // reachable: pointing `defaultSort` at `cpuPercent asc` fills the top of the window with the
    // idle processes, all reading 0, and every ordering assertion below passes on it. Requiring two
    // distinct values is what makes "descending" a claim rather than a coincidence. The top of a
    // cpu-descending window always varies here: the monolith and its sampler are themselves busy,
    // which is the same fact `rows update across a sample tick` already relies on.
    expect(
      new Set(values).size,
      `frame ${String(frame)} is degenerate: ${values.join(', ')}`
    ).toBeGreaterThan(1);
    expect(sortedDesc(values), `frame ${String(frame)}: ${values.join(', ')}`).toBe(true);
    await page.waitForTimeout(600); // spans a sampler tick, so each frame is a fresh re-rank
  }
});

test('declared column formats reach the screen (ADR-0034, #182)', async ({ page }) => {
  await boot(page);
  const live = `${PANEL} .sc-row[data-key]`;
  await expect(page.locator(live).first()).toBeVisible({ timeout: 15_000 });

  // The defect this ADR opened on: `cpuPercent` is a float64 and rendered as the exact double,
  // `12.437500000000002`. It now declares `0.0'%'` — one fraction digit and a LITERAL percent sign,
  // no rescale, because the value is already a percentage. Asserting the SHAPE rather than a value
  // is deliberate: these are live host processes and the number moves every second, but a column
  // that lost its format would show many digits or none of them, and either fails this.
  await expect(page.locator(`${live} .sc-cell[data-col="cpuPercent"]`).first()).toHaveText(
    /^\d+\.\d%$/
  );

  // `rssBytes` is an int64 declaring `#,##0`. Every real process has an RSS above a megabyte, so a
  // separator is always expected here — a pattern that silently stopped grouping would show a bare
  // run of digits, which this rejects.
  await expect(page.locator(`${live} .sc-cell[data-col="rssBytes"]`).first()).toHaveText(
    /^\d{1,3}(,\d{3})+$/
  );

  // The issue's other half, and the DATE grammar end to end: `startTime` is a `timestamp` that
  // rendered as `1757520220197000` — a raw epoch in microseconds — and now declares
  // `yyyy-MM-dd HH:mm:ss`. The type default already produced this exact layout, so the assertion
  // below would pass without a format; what makes it a claim is the grammar SELECTION, which is
  // pinned in `grammar.json` where a render check cannot reach it.
  await expect(page.locator(`${live} .sc-cell[data-col="startTime"]`).first()).toHaveText(
    /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/
  );
});
