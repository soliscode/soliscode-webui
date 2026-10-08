import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';
import { linkPanelTo } from '../e2e/helpers';

/**
 * The process-detail panel (#180 slice 1, ADR-0033): a `record` view scoped by a view PARAMETER that
 * a `parameter` consume reaction writes.
 *
 * Authored entirely in server metadata — a `record` view, one param, one consume rule — so what this
 * suite proves is that the framework carries it end to end: publish accepts the document, the client
 * interprets it, the link writes the param, the param scopes the subscription, and the row that
 * comes back is the one that was clicked.
 *
 * It needs a browser and a server. The unit suite can pin the four states and the atomic write over a
 * fake channel, but "the row on screen is the process you clicked" spans the emit, the bus, the
 * reaction, the resubscribe and the render — every seam this slice adds, and the only place they are
 * all real at once.
 */

const DETAIL = '[data-sc-panel="panel.process-detail"]';

/** Process names contain `+`, `.` and parentheses; a raw name in a RegExp would match the wrong thing. */
const escapeForRegExp = (value: string): string => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
const PROCESSES = '[data-sc-panel="panel.processes"]';

/**
 * Bring a panel forward and WAIT for it, rather than clicking its tab and assuming.
 *
 * A tab click can be swallowed — by a menu overlay still closing, by a panel still mounting — and the
 * next step then acts on a panel that is in the DOM and not on screen. Playwright reports that as
 * "element is not visible" against the row you asked for, which reads as a broken grid rather than as
 * a tab switch that never happened. Waiting on the panel makes the failure name the right thing, and
 * removes the race rather than budgeting for it.
 */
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

/** Open the detail panel from the catalog — it is not in the first-run layout. */
async function openDetail(page: Page): Promise<void> {
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator('[data-panel="panel.process-detail"]').click();
  const drawer = page.locator('.ant-drawer-content');
  if (await drawer.isVisible()) {
    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
  }
  await expect(page.locator(DETAIL)).toBeVisible({ timeout: 15_000 });
}

test('a record view starts UNSET, and says so rather than showing an arbitrary row', async ({
  page,
}) => {
  // Unset is a state, not a default (ADR-0033 §1). A detail panel that opened on whichever process
  // happened to sort first would be a wrong answer that looks like a right one.
  await boot(page);
  await openDetail(page);
  await expect(page.locator(`${DETAIL} [data-testid="record-view"]`)).toHaveAttribute(
    'data-state',
    'unset'
  );
});

test('linking it to Processes and clicking a row shows THAT process', async ({ page }) => {
  await boot(page);
  await openDetail(page);
  await linkPanelTo(page, 'panel.process-detail', 'Processes');

  // Bring Processes forward and click a row. The detail panel is keep-alive behind it — it declares
  // linking — so it keeps its subscription while hidden.
  await show(page, 'Processes', PROCESSES);
  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row[data-key]`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(1);

  /**
   * Click a row and read back WHAT WAS SELECTED, rather than reading a row and trusting it to still
   * be there when the click lands.
   *
   * The processes table is live and sorted by CPU%, so rows reorder between samples: an earlier
   * version of this spec read `nth(1)`'s pid, clicked `nth(1)`, and compared the detail against a
   * process that had moved in between — it failed with two real pids, neither of them wrong. The
   * selection is keyed by row, so reading it after the click is the only account of what happened.
   */
  const selectRow = async (index: number): Promise<{ pid: string; name: string }> => {
    // Scroll it into view first. The grid is virtualized, so a row can be in the DOM (overscan) and
    // outside the scroll viewport — Playwright reports that as "element is not visible" against a
    // cell it just resolved, which reads as a broken grid rather than as a row that needs scrolling
    // to. Row 0 is USUALLY in view — not always: once this panel has been shown and
    // hidden the grid can be scrolled, which is how the format test below first failed.
    //
    // ...and `rows` filters `[data-key]`, which is what makes a row LIVE (#166). Without it the
    // locator also matched RETIRED POOL rows — `display: none`, bound to nothing — so `nth(index)`
    // could resolve one and this very call would time out with "element is not visible" against a
    // cell that is genuinely invisible. `processes.spec.ts` was fixed for exactly this and says so;
    // this file was not, which is why the failure moved between specs that share this helper.
    const cell = rows.nth(index).locator('[data-col="pid"]');
    await cell.scrollIntoViewIfNeeded();
    await cell.click();
    const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
    await expect(selected).toHaveCount(1);
    return {
      pid: ((await selected.locator('[data-col="pid"]').textContent()) ?? '').trim(),
      name: ((await selected.locator('[data-col="name"]').textContent()) ?? '').trim(),
    };
  };
  const showDetail = async (): Promise<void> => show(page, 'Process Detail', DETAIL);
  const showProcesses = async (): Promise<void> => show(page, 'Processes', PROCESSES);

  const first = await selectRow(0);
  expect(first.pid).not.toBe('');

  await showDetail();
  const record = page.locator(`${DETAIL} [data-testid="record-view"]`);
  await expect(record).toHaveAttribute('data-state', 'found', { timeout: 20_000 });
  // The row that was clicked, by BOTH its key and a non-key field: the pid alone would also pass if
  // the view were echoing the scope it was given rather than the row the server returned.
  await expect(page.locator(`${DETAIL} [data-value="pid"]`)).toHaveText(first.pid);
  await expect(page.locator(`${DETAIL} [data-value="name"]`)).toHaveText(first.name);
  // Every column of the bound table, not just the mapped one — "all the process info" is the point.
  await expect(page.locator(`${DETAIL} [data-value="state"]`)).toBeVisible();
  await expect(page.locator(`${DETAIL} [data-value="threadCount"]`)).toBeVisible();
  // …including the DETAIL columns the list view does not show (#180 slice 3). `commandLine` is the
  // one worth asserting has CONTENT rather than merely existing: it is the field the whole slice is
  // for, and an empty string would render an empty definition that `toBeVisible` still passes.
  await expect(page.locator(`${DETAIL} [data-value="path"]`)).toBeVisible();
  await expect(page.locator(`${DETAIL} [data-value="parentPid"]`)).toBeVisible();
  await expect(page.locator(`${DETAIL} [data-value="commandLine"]`)).not.toBeEmpty();
  // …and a TIMESTAMP renders as a date-time rather than an epoch (#182, ADR-0034 §1) — with no
  // `format` in the metadata, from the column's declared type alone. Asserted in BOTH panels, since
  // each had its own stringifier and that is exactly how the defect spread from one to the other.
  const dateTime = /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d$/;
  await expect(page.locator(`${DETAIL} [data-value="startTime"]`)).toHaveText(dateTime);
  await show(page, 'Processes', PROCESSES);
  await expect(page.locator(`${PROCESSES} .sc-row.sc-selected [data-col="startTime"]`)).toHaveText(
    dateTime
  );
  await showDetail();

  // A SECOND selection re-points it — the param is a live scope, not a one-shot seed.
  await showProcesses();
  let second = await selectRow(1);
  if (second.pid === first.pid) {
    // The list reordered under the first click; take the next row rather than asserting a re-point
    // that is not one.
    second = await selectRow(2);
  }
  expect(second.pid).not.toBe(first.pid);
  await showDetail();
  await expect(page.locator(`${DETAIL} [data-value="pid"]`)).toHaveText(second.pid, {
    timeout: 20_000,
  });
  await expect(page.locator(`${DETAIL} [data-value="name"]`)).toHaveText(second.name);
});

test('the dropdown sets the process, and a LINK moves the dropdown', async ({ page }) => {
  // The claim ADR-0033 is built around, and the only place it can be checked: one slot, written by a
  // control and by a `parameter` reaction, and RENDERED by that control. If the two were ever kept in
  // step rather than being the same state, this is where it would show — a dropdown reading one
  // process while the record below it reads another.
  await boot(page);
  await openDetail(page);

  const combo = page.locator(`${DETAIL} [data-param-control="Process"] .ant-select`);
  await expect(combo).toBeVisible({ timeout: 20_000 });

  // Pick from the list: the control writes the param, which scopes the subscription.
  await combo.click();
  const dropdown = page.locator('.ant-select-dropdown:visible');
  const firstOption = dropdown.locator('.ant-select-item-option').first();
  await expect(firstOption).toBeVisible({ timeout: 20_000 });
  const pickedLabel = ((await firstOption.textContent()) ?? '').trim();
  await firstOption.click();

  const record = page.locator(`${DETAIL} [data-testid="record-view"]`);
  await expect(record).toHaveAttribute('data-state', 'found', { timeout: 20_000 });
  await expect(page.locator(`${DETAIL} [data-value="name"]`)).toHaveText(pickedLabel);
  const pickedPid = (
    (await page.locator(`${DETAIL} [data-value="pid"]`).textContent()) ?? ''
  ).trim();

  // Now drive the SAME slot from a link, and assert the CONTROL moved — not merely the record.
  await linkPanelTo(page, 'panel.process-detail', 'Processes');
  await show(page, 'Processes', PROCESSES);
  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row[data-key]`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(3);
  let linked = { pid: '', name: '' };
  for (const index of [0, 1, 2, 3]) {
    await rows.nth(index).locator('[data-col="pid"]').click();
    const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
    const pid = ((await selected.locator('[data-col="pid"]').textContent()) ?? '').trim();
    if (pid !== pickedPid) {
      linked = {
        pid,
        name: ((await selected.locator('[data-col="name"]').textContent()) ?? '').trim(),
      };
      break;
    }
  }
  expect(linked.pid).not.toBe('');

  await show(page, 'Process Detail', DETAIL);
  await expect(page.locator(`${DETAIL} [data-value="pid"]`)).toHaveText(linked.pid, {
    timeout: 20_000,
  });
  // THE assertion: the control's own rendered value followed the link. The record moving proves the
  // subscription re-scoped; only this proves the control is reading the same slot rather than
  // holding one of its own.
  //
  // Either the option's LABEL or the raw VALUE, because both are correct and which one appears is a
  // fact about the live machine: the option list is the top 200 by CPU, and a linked process outside
  // it is injected labelled by its pid (ADR-0033 §2). Asserting only the name would fail whenever
  // the row clicked happens to be a quiet process — a test that depends on the CPU load of the
  // machine running it. The injected branch is pinned exactly, where it can be constructed, in
  // `record-view.test.ts`.
  // The CONTROL's own element, not an antd internal class: the selected text lives in
  // `.ant-select-selection-item` in some modes and not others, and a test pinned to that renders
  // "element(s) not found" for a control that is on screen showing the right thing — which is what
  // this assertion did first.
  await expect(page.locator(`${DETAIL} [data-param-control="Process"]`)).toContainText(
    new RegExp(`${escapeForRegExp(linked.name)}|${escapeForRegExp(linked.pid)}`)
  );
});

test('the detail panel renders its declared formats too (ADR-0034, #182)', async ({ page }) => {
  await boot(page);
  await openDetail(page);
  await linkPanelTo(page, 'panel.process-detail', 'Processes');
  await show(page, 'Processes', PROCESSES);

  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row[data-key]`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(1);

  // `scrollIntoViewIfNeeded` before the click, as the spec above already does: the grid is
  // virtualized, so a row can be in the DOM (overscan) and outside the scroll viewport, and
  // Playwright reports that as "element is not visible" against a cell it has just resolved. The
  // comment above says row 0 is always in view; it is not, once this panel has been shown and
  // hidden, and the first version of this test failed on exactly that.
  const cell = rows.first().locator('[data-col="pid"]');
  await cell.scrollIntoViewIfNeeded();
  await cell.click();
  await expect(page.locator(`${PROCESSES} .sc-row.sc-selected`)).toHaveCount(1);

  await show(page, 'Process Detail', DETAIL);
  // Wait for the record to arrive before reading fields, rather than racing the subscription.
  await expect(page.locator(`${DETAIL} [data-testid="record-view"]`)).toHaveAttribute(
    'data-state',
    'found',
    { timeout: 20_000 }
  );

  // The record view declares the SAME formats as the grid. It reached none of them until the MR
  // review: `interpretApp` built a `tableConfig` only for `type === 'table'`, so a record view saw
  // an empty column config and fell back to type defaults — silently, on the one surface whose
  // whole point is that it agrees with the grid (ADR-0034 §4).
  await expect(page.locator(`${DETAIL} [data-value="cpuPercent"]`)).toHaveText(/^\d+\.\d%$/);
  await expect(page.locator(`${DETAIL} [data-value="rssBytes"]`)).toHaveText(/^\d{1,3}(,\d{3})+$/);

  // The `intl` escape hatch, end to end: `virtualBytes` declares a unit style with OUR `scale`, so a
  // raw byte count renders as `423.5 GB`. Neither half is expressible as a pattern — a unit name is
  // locale data and the scale is arithmetic — which is the reason this shape exists.
  await expect(page.locator(`${DETAIL} [data-value="virtualBytes"]`)).toHaveText(
    /^[\d,]+(\.\d)? GB$/
  );
});
