import { spawn, type ChildProcess } from 'node:child_process';
import { basename } from 'node:path';

import { type Locator, type Page } from '@playwright/test';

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

/** The process name the test's own children report: `node` usually, `nodejs` on some distributions. */
const OWN_NAME = basename(process.execPath);

/** Names that could be confused in a substring check — either contains the other. */
const overlaps = (a: string, b: string): boolean => a.includes(b) || b.includes(a);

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

/** A process the test started itself: alive until `finally`, busy, and named in its own argv. */
interface OwnProcess {
  child: ChildProcess;
  pid: number;
  /** A unique argv entry, so the detail panel's command line can say WHICH `node` it is showing. */
  marker: string;
}

let spawnedCount = 0;

/**
 * A process of the test's OWN to select: alive for the whole test, and BUSY (#254).
 *
 * The specs used to click the top rows of the live CPU% sort. On a machine running a build those
 * are compiler and bundler workers that live for seconds, so the process clicked could exit before
 * the detail panel was read — the panel then correctly said "No longer available", and the spec
 * failed on a missing field. Reproduced beside short-lived multi-threaded CPU burners: the reported
 * failure exactly, with the panel naming the burner's pid.
 *
 * ALIVE, because it is ours and is killed only in `finally`. BUSY (~30% of a core), because idle rows
 * misbehaved when tried instead: picking long-lived idle processes (oldest first) failed 1 run in 6
 * at ordinary load, with a LIVE process reading "No longer available" for 20s. #260 has the evidence
 * and a hypothesis (an idle row is never patched, so nothing corrects a wrong empty first answer);
 * it is not established. A busy row is patched every sweep, and showed nothing of the kind.
 */
function spawnBusy(): OwnProcess {
  spawnedCount += 1;
  const marker = `sc-e2e-254-${String(process.pid)}-${String(spawnedCount)}`;
  const child = spawn(
    process.execPath,
    [
      '-e',
      // A third of each 100ms spent spinning, for at most three minutes even if `finally` is skipped.
      'const end = Date.now() + 180_000; const t = setInterval(() => { const s = Date.now() + 30; ' +
        'while (Date.now() < s) {} if (Date.now() > end) clearInterval(t); }, 100);',
      marker,
    ],
    { stdio: 'ignore' }
  );
  // A spawn failure is reported by the missing pid below; unlistened, its 'error' event would crash
  // the worker instead.
  child.on('error', () => undefined);
  if (child.pid === undefined) {
    throw new Error('the busy child did not start');
  }
  return { child, pid: child.pid, marker };
}

/**
 * Filter Processes to exactly `own`'s pid and click its row, then read back what was SELECTED.
 *
 * By the grid's own pid filter (a bare number is equality), not by position or by a name search: the
 * CPU% order moves every sample, a virtualized grid renders only the rows near the top, and a name
 * search for `node` narrows to exactly what a JS build churns (review). One row, so nothing can push
 * it out of view or rebind it mid-click — and the click is retried as a unit if it ever lands while
 * the filter's answer is still arriving.
 */
async function selectProcess(page: Page, own: OwnProcess): Promise<{ pid: string; name: string }> {
  await page.locator(`${PROCESSES} .sc-filter-row [data-col="pid"]`).fill(String(own.pid));
  const cell = page.locator(`${PROCESSES} .sc-row[data-key="${String(own.pid)}"] [data-col="pid"]`);
  const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
  let picked = { pid: '', name: '' };
  await expect(async () => {
    await cell.click({ timeout: 5_000 });
    await expect(selected).toHaveCount(1, { timeout: 2_000 });
    picked = {
      pid: ((await selected.locator('[data-col="pid"]').textContent()) ?? '').trim(),
      name: ((await selected.locator('[data-col="name"]').textContent()) ?? '').trim(),
    };
    expect(picked.pid).toBe(String(own.pid));
  }).toPass({ timeout: 20_000 });
  return picked;
}

/**
 * Pick from the dropdown until the record is FOUND, retrying only for a process that has provably
 * EXITED (#254). It guarantees "found once", not "stays alive": what follows tolerates an exit.
 *
 * The options are the top 200 by CPU, so the first is the busiest process — under a parallel build, a
 * worker that lives for seconds and can exit between the pick and the answer. The control has no
 * steadier order to borrow, and its options name a process only by name, so the test cannot pick
 * one of its own. A "No longer available" is therefore retried only when the OS says the pid it names
 * is gone.
 *
 * Names overlapping `avoidName` are skipped, and a pick that lands on one anyway (the list re-sorts
 * under the click) is retried: the link later moves the control to a process with that name, and the
 * final check is a SUBSTRING match, so `nodemon` would let "the control followed the link" pass
 * without the control moving (review).
 */
async function pickUntilFound(
  page: Page,
  combo: Locator,
  record: Locator,
  avoidName: string
): Promise<{ pid: string; name: string }> {
  for (let attempt = 1; ; attempt += 1) {
    await combo.click();
    const option = page
      .locator('.ant-select-dropdown:visible .ant-select-item-option')
      .filter({ hasNotText: avoidName })
      .first();
    await expect(option).toBeVisible({ timeout: 5_000 });
    await option.click();
    // Polled to an OUTCOME, not to the first state seen: a live process's record can pass through a
    // brief `not-found` before a patch corrects it (seen for a busy pid with no churn at all, #260).
    // So a live pid is waited out; only a pid the OS says is gone ends the wait early, as "exited".
    //
    // The fields are read IN the poll that sees `found`, not after it: a short-lived process can be
    // found and gone a moment later, and a read after the wait then waits for fields that no longer
    // render (measured under churn). Found-and-read is one outcome; anything less polls on.
    let outcome = '';
    let picked = { pid: '', name: '' };
    await expect
      .poll(
        async () => {
          const state = await record.getAttribute('data-state');
          if (state === 'found') {
            picked = {
              pid: (await valueOf(page, 'pid')) ?? '',
              name: (await valueOf(page, 'name')) ?? '',
            };
            if (picked.pid === '' || picked.name === '') {
              return (outcome = 'loading');
            }
            return (outcome = overlaps(picked.name, avoidName) ? 'collided' : 'found');
          }
          if (state !== 'not-found') {
            return (outcome = state ?? '');
          }
          const pid = Number(/pid (\d+)/.exec((await record.textContent()) ?? '')?.[1]);
          return (outcome = Number.isInteger(pid) && !isAlive(pid) ? 'exited' : 'not-found');
        },
        {
          timeout: 15_000,
          message: 'the pick reached neither found nor an OS-confirmed exit (see received)',
        }
      )
      .toMatch(/^(found|exited|collided)$/);
    if (outcome === 'found') {
      return picked;
    }
    expect(attempt, `five picks ended ${outcome}, none found`).toBeLessThan(5);
  }
}

/** One field of the detail panel, or undefined if it is not rendered right now (never waits long). */
async function valueOf(page: Page, field: string): Promise<string | undefined> {
  const value = page.locator(`${DETAIL} [data-value="${field}"]`);
  return (await value.count()) === 0 ? undefined : ((await value.textContent()) ?? '').trim();
}

/**
 * `kill(pid, 0)` signals nothing; it only asks whether the pid exists (EPERM: it does, not ours).
 * A zombie also reads as alive, so an exited-but-unreaped process is waited out rather than retried.
 */
function isAlive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch (error) {
    return (error as NodeJS.ErrnoException).code === 'EPERM';
  }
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
  const own: OwnProcess[] = [];
  try {
    own.push(spawnBusy());
    own.push(spawnBusy());
    const [ownFirst, ownSecond] = own;
    if (ownFirst === undefined || ownSecond === undefined) {
      throw new Error('unreachable: two children were spawned');
    }
    await clickedRowShowsThatProcess(page, ownFirst, ownSecond);
  } finally {
    for (const spawned of own) {
      spawned.child.kill();
    }
  }
});

async function clickedRowShowsThatProcess(
  page: Page,
  ownFirst: OwnProcess,
  ownSecond: OwnProcess
): Promise<void> {
  await boot(page);
  await openDetail(page);
  await linkPanelTo(page, 'panel.process-detail', 'Processes');

  // Bring Processes forward and click a row. The detail panel is keep-alive behind it — it declares
  // linking — so it keeps its subscription while hidden.
  await show(page, 'Processes', PROCESSES);
  const showDetail = async (): Promise<void> => show(page, 'Process Detail', DETAIL);
  const showProcesses = async (): Promise<void> => show(page, 'Processes', PROCESSES);

  const first = await selectProcess(page, ownFirst);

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
  // Its content is OUR marker, too: every candidate is a `node`, so the name alone tells our two
  // children apart from nothing — this is what makes "the row the server returned" specific.
  await expect(page.locator(`${DETAIL} [data-value="commandLine"]`)).toContainText(ownFirst.marker);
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
  const second = await selectProcess(page, ownSecond);
  expect(second.pid).not.toBe(first.pid);
  await showDetail();
  await expect(page.locator(`${DETAIL} [data-value="pid"]`)).toHaveText(second.pid, {
    timeout: 20_000,
  });
  await expect(page.locator(`${DETAIL} [data-value="name"]`)).toHaveText(second.name);
  await expect(page.locator(`${DETAIL} [data-value="commandLine"]`)).toContainText(
    ownSecond.marker
  );
}

test('the dropdown sets the process, and a LINK moves the dropdown', async ({ page }) => {
  // Up to five picks of at most 20s each can be needed under churn, before the link half runs.
  test.setTimeout(150_000);
  // The claim ADR-0033 is built around, and the only place it can be checked: one slot, written by a
  // control and by a `parameter` reaction, and RENDERED by that control. If the two were ever kept in
  // step rather than being the same state, this is where it would show — a dropdown reading one
  // process while the record below it reads another.
  await boot(page);
  await openDetail(page);

  const combo = page.locator(`${DETAIL} [data-param-control="Process"] .ant-select`);
  await expect(combo).toBeVisible({ timeout: 20_000 });

  // Pick from the list: the control writes the param, which scopes the subscription.
  const record = page.locator(`${DETAIL} [data-testid="record-view"]`);
  // Never a `node`: the link below moves the control to the test's own `node`, and the final check
  // can only tell the two apart if neither name contains the other.
  const { pid: pickedPid, name: pickedName } = await pickUntilFound(page, combo, record, OWN_NAME);
  // The record and the CONTROL agree — read back after the pick, never the label read before the
  // click: the options are live, sorted by CPU, and one read-then-click picked `javac` under a label
  // that said `node` (#254). Either rendering of the control, as at the end of this test.
  await expect(page.locator(`${DETAIL} [data-param-control="Process"]`)).toContainText(
    new RegExp(`${escapeForRegExp(pickedName)}|${escapeForRegExp(pickedPid)}`)
  );

  // Now drive the SAME slot from a link, and assert the CONTROL moved — not merely the record.
  await linkPanelTo(page, 'panel.process-detail', 'Processes');
  await show(page, 'Processes', PROCESSES);
  // Our own process, which the dropdown cannot have picked: it is spawned only now, after the pick.
  const own = spawnBusy();
  try {
    await linkTheDropdownToOwnProcess(page, own, pickedPid, pickedName);
  } finally {
    own.child.kill();
  }
});

async function linkTheDropdownToOwnProcess(
  page: Page,
  own: OwnProcess,
  pickedPid: string,
  pickedName: string
): Promise<void> {
  const linked = await selectProcess(page, own);
  expect(linked.pid).not.toBe(pickedPid);
  // Otherwise the name branch of the final check passes on the control's OLD label.
  expect(overlaps(linked.name, pickedName), `${linked.name} vs ${pickedName}`).toBe(false);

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
  // ...and the OLD label is gone, so the check above cannot be satisfied by what was there before.
  await expect(page.locator(`${DETAIL} [data-param-control="Process"]`)).not.toContainText(
    pickedName
  );
}

test('the detail panel renders its declared formats too (ADR-0034, #182)', async ({ page }) => {
  const own = spawnBusy();
  try {
    await detailRendersFormats(page, own);
  } finally {
    own.child.kill();
  }
});

async function detailRendersFormats(page: Page, own: OwnProcess): Promise<void> {
  await boot(page);
  await openDetail(page);
  await linkPanelTo(page, 'panel.process-detail', 'Processes');
  await show(page, 'Processes', PROCESSES);
  await selectProcess(page, own);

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
}
