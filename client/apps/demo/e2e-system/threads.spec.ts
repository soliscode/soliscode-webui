import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';
import { linkPanelTo } from '../e2e/helpers';

/**
 * The Threads panel (#184, ADR-0035): a `table` view SCOPED by a source param.
 *
 * This is the first table whose scope reaches the DATA SOURCE rather than being applied on rows the
 * server already held. `pid` is a param, not a filter — a host runs tens of thousands of threads and
 * "all threads" is a listing nobody wants, while one process's threads is a single cheap read — so
 * what this suite proves is that a click travels all the way to the OS: the link writes the param,
 * the param rides the SUBSCRIBE, the server resolves it into a scope, demand carries it to the
 * adapter, and the plugin asks the OS about that one process.
 *
 * **It has to be here, and it has to use two scopes.** Every scope of a table shares one materialized
 * store on the UI server, and a scope's rows only reach it because something demanded that scope. With
 * one subscription live, removing the membership predicate entirely changes nothing observable. The
 * server-side suite therefore cannot see the failure this spec exists for, and did not: the predicate
 * was applied at SUBSCRIBE and dropped on the full-state SUBSCRIBE_UPDATE path, and every Java test
 * stayed green while the panel accumulated every process ever selected.
 */
const THREADS = '[data-sc-panel="panel.process-threads"]';
const PROCESSES = '[data-sc-panel="panel.processes"]';

async function show(page: Page, title: string, panel: string): Promise<void> {
  await page
    .locator('.sc-panel-tab', { hasText: title })
    .locator('.dv-default-tab-content')
    .click();
  await expect(page.locator(panel)).toBeVisible({ timeout: 15_000 });
}

async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator(`${PROCESSES} .sc-row[data-key]`).first()).toBeVisible({
    timeout: 20_000,
  });
}

/** Open the Threads panel from the catalog — it is not in the first-run layout. */
async function openThreads(page: Page): Promise<void> {
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator('[data-panel="panel.process-threads"]').click();
  const drawer = page.locator('.ant-drawer-content');
  if (await drawer.isVisible()) {
    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
  }
  await expect(page.locator(THREADS)).toBeVisible({ timeout: 15_000 });
}

/**
 * Click a process row and read back WHAT WAS SELECTED.
 *
 * The processes table is live and sorted by CPU%, so rows reorder between samples: reading a row and
 * then clicking it can select a different process than the one that was read. The selection is keyed
 * by row, so reading it after the click is the only account of what actually happened.
 */
async function selectProcess(page: Page, index: number): Promise<string> {
  // `[data-key]` is what makes a row LIVE (#166): without it this also matches RETIRED POOL rows,
  // which are `display: none` and bound to nothing, so `nth(index)` can resolve one and the
  // `scrollIntoViewIfNeeded` below times out with "element is not visible" against a cell that is
  // genuinely invisible. `processes.spec.ts` filters its INDEXED queries for exactly this reason;
  // this file and `process-detail.spec.ts` did not, which is why the failure wandered between them.
  //
  // Every `.sc-row` query in this suite now filters, including the `.first()` boot waits — five of
  // those were left bare, and a `.first()` re-resolves per poll, so a retired row there is a flake
  // rather than a deterministic failure. That is a weaker symptom of the same defect, not a
  // different one, which is why it outlived the first fix.
  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row[data-key]`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(2);
  const cell = rows.nth(index).locator('[data-col="pid"]');
  await cell.scrollIntoViewIfNeeded();
  await cell.click();
  const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
  await expect(selected).toHaveCount(1);
  return ((await selected.locator('[data-col="pid"]').textContent()) ?? '').trim();
}

/** The distinct `pid` values the Threads grid is currently showing. */
async function shownPids(page: Page): Promise<string[]> {
  const cells = page.locator(`${THREADS} .sc-grid-body .sc-row[data-key] [data-col="pid"]`);
  const texts = await cells.allTextContents();
  return [...new Set(texts.map((t) => t.trim()).filter((t) => t !== ''))];
}

test('a scoped table view starts UNSET rather than showing every process at once', async ({
  page,
}) => {
  // A scoped table with no scope is not a broader query — it would be every process's threads, which
  // is the read the param exists to prevent. So "nothing selected" is a state, not a default.
  await boot(page);
  await openThreads(page);
  await expect(page.locator(`${THREADS} [data-testid="scoped-table-unset"]`)).toBeVisible({
    timeout: 15_000,
  });
});

test('selecting a process loads THAT process’s threads, and re-selecting re-scopes', async ({
  page,
}) => {
  await boot(page);
  await openThreads(page);
  await linkPanelTo(page, 'panel.process-threads', 'Processes');

  await show(page, 'Processes', PROCESSES);
  const first = await selectProcess(page, 0);
  expect(first).not.toBe('');

  await show(page, 'Threads', THREADS);
  // The view LEFT unset first. Without this, "no rows" and "the param never arrived" are the same
  // observation, and the failure names the wrong one.
  await expect(page.locator(`${THREADS} [data-testid="scoped-table-unset"]`)).toBeHidden({
    timeout: 30_000,
  });
  await expect
    .poll(async () => (await shownPids(page)).length, { timeout: 30_000 })
    .toBeGreaterThan(0);
  expect(await shownPids(page)).toEqual([first]);

  // A DIFFERENT process. This is where the accumulation bug showed: the shared store now holds both
  // processes' threads, so a view that is not scoped shows both — and because a tid repeats across
  // processes it reads as duplicate rows rather than as a missing predicate.
  await show(page, 'Processes', PROCESSES);
  const second = await selectProcess(page, 1);
  test.skip(second === first, 'the grid re-sorted onto the same process; nothing to compare');

  await show(page, 'Threads', THREADS);
  // Wait for the new scope to arrive, THEN hold: the first half is a presence (poll is right for it),
  // the second is an absence and needs a window — see the sort spec below for what first-sight
  // polling hid.
  await expect
    .poll(async () => (await shownPids(page)).includes(second), { timeout: 30_000 })
    .toBe(true);
  await page.waitForTimeout(6_000);
  expect(await shownPids(page)).toEqual([second]);
});

test('the scope survives a sort — a full-state SUBSCRIBE_UPDATE must not withdraw it', async ({
  page,
}) => {
  // The regression this spec exists for. SUBSCRIBE_UPDATE is full-state: the filter it carries
  // REPLACES the live one. The scope predicate was applied at SUBSCRIBE and not re-applied here, so
  // the first sort silently un-scoped the subscription and the panel filled with every scope the
  // shared store happened to hold.
  await boot(page);
  await openThreads(page);
  await linkPanelTo(page, 'panel.process-threads', 'Processes');

  // TWO scopes, so the shared store holds more than one process's threads. With one, withdrawing the
  // predicate changes nothing and this test would pass against the bug.
  await show(page, 'Processes', PROCESSES);
  await selectProcess(page, 0);
  await show(page, 'Threads', THREADS);
  await expect(page.locator(`${THREADS} [data-testid="scoped-table-unset"]`)).toBeHidden({
    timeout: 30_000,
  });
  await expect
    .poll(async () => (await shownPids(page)).length, { timeout: 30_000 })
    .toBeGreaterThan(0);

  await show(page, 'Processes', PROCESSES);
  const target = await selectProcess(page, 1);
  await show(page, 'Threads', THREADS);
  await expect
    .poll(async () => (await shownPids(page)).join(','), { timeout: 30_000 })
    .toBe(target);

  // Now sort: an ordinary full-state update that carries no filter of its own.
  const header = page.locator(`${THREADS} .sc-grid-header [data-col="tid"]`);
  await header.click();

  // PROVE the sort took effect before asserting what survived it. The grid marks the sorted column
  // with a ▲/▼ in its header label, and without this the test passes when the click does nothing —
  // which it did: the first version of this spec passed with the bug deliberately reintroduced,
  // because no SUBSCRIBE_UPDATE was ever sent. A test whose trigger silently no-ops cannot fail.
  await expect(header).toHaveText(/[▲▼]/, { timeout: 15_000 });

  /**
   * Assert over a WINDOW, not on first sight.
   *
   * This is an ABSENCE assertion — no other process's rows may appear — and the contamination arrives
   * on the next delta AFTER the update, not with it. `expect.poll(...).toBe(target)` is satisfied by
   * its first matching sample, so it returned while the grid still held only the target and reported
   * a pass. Verified: with the bug reintroduced this spec passed twice, and only showed
   * `pids=["7381","8923"]` once a settle was added. A test for something not happening has to wait
   * out the interval in which it would happen.
   */
  await page.waitForTimeout(6_000);
  expect(await shownPids(page)).toEqual([target]);
});

test('the dropdown scopes the list, and a LINK moves the dropdown (#323)', async ({ page }) => {
  test.setTimeout(150_000);
  // A table view's `control` used to parse and render nothing: authored state that looked configured
  // and did nothing. This proves the shell mounts it on a table view and that it writes the ONE slot
  // the `parameter` reaction writes — the pick re-scopes the grid, and a link moves the control.
  await boot(page);
  await openThreads(page);
  const control = page.locator(`${THREADS} [data-param-control="Process"]`);
  const combo = control.locator('.ant-select');
  await expect(combo).toBeVisible({ timeout: 20_000 });

  // Pick from the list (the top 200 by CPU). Not the FIRST option: the busiest process is often a
  // build worker that exits between the pick and the answer (measured: the first run of this test
  // picked one, which left the list and showed no threads). A quieter one further down is usually a
  // long-lived daemon. Each retry moves further down rather than re-picking the same casualty.
  let attempt = 0;
  await expect(async () => {
    attempt += 1;
    await combo.click();
    const option = page
      .locator('.ant-select-dropdown:visible .ant-select-item-option')
      .nth(10 + attempt * 7);
    await option.scrollIntoViewIfNeeded();
    await option.click();
    await expect(page.locator(`${THREADS} [data-testid="scoped-table-unset"]`)).toBeHidden({
      timeout: 10_000,
    });
    await expect.poll(async () => (await shownPids(page)).length, { timeout: 10_000 }).toBe(1);
  }).toPass({ timeout: 90_000 });
  const [picked] = await shownPids(page);

  // Now the link drives the SAME slot, and the control has to follow it. Either the option's label
  // or the raw pid: a process outside the top 200 is injected labelled by its value (ADR-0033 §2).
  await linkPanelTo(page, 'panel.process-threads', 'Processes');
  await show(page, 'Processes', PROCESSES);
  // The control has to MOVE for the assertion below to mean anything, so a row that re-sorted onto
  // the process the dropdown already shows is passed over rather than skipping this half.
  let linked = await selectProcess(page, 1);
  for (let row = 2; linked === picked && row < 6; row += 1) {
    linked = await selectProcess(page, row);
  }
  expect(linked).not.toBe(picked);
  const name = (
    (await page.locator(`${PROCESSES} .sc-row.sc-selected [data-col="name"]`).textContent()) ?? ''
  ).trim();
  await show(page, 'Threads', THREADS);
  await expect
    .poll(async () => (await shownPids(page)).join(','), { timeout: 30_000 })
    .toBe(linked);
  const escape = (text: string): string => text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
  await expect(control).toContainText(
    new RegExp(name === '' ? escape(linked) : `${escape(name)}|${escape(linked)}`)
  );
});
