import { spawn, type ChildProcess } from 'node:child_process';
import { readFileSync } from 'node:fs';

import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';

// #155: the kill / force-kill actions on the processes panel, against the live monolith under the
// `demo-system` profile.
//
// This suite exists at this altitude on purpose (#150). The whole feature is metadata plus a server
// plugin — no client code changed — so nothing below the browser proves the controls render at all,
// and the recurring failure of this framework is a control that publishes cleanly and is then *not
// the control that was declared*: a dropdown rendered as a button, a row action whose guard could
// only ever be false, an affordance nobody wired.
//
// The two destructive tests kill only a process this suite spawned itself. They are the only place
// the command is proven to be serviced end to end.

const PANEL = '[data-sc-panel="panel.processes"]';
const TOOLBAR = '.sc-view-toolbar[data-view-toolbar="panel.processes/processes"]';

async function boot(page: Page): Promise<void> {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator('[data-testid="shell-root"]')).toHaveAttribute('data-ready', 'true', {
    timeout: 20_000,
  });
  await expect(page.locator(`${PANEL} .sc-row[data-key]`).first()).toBeVisible({ timeout: 20_000 });
}

/** Rows in VISUAL order — the pool recycles, so DOM order (`nth`) is recycle order, not position. */
function row(page: Page, visualIndex: number) {
  return page.locator(`${PANEL} .sc-row[aria-rowindex="${String(visualIndex)}"]`);
}

/**
 * Bring a just-spawned process into view by sorting on `startTime` descending.
 *
 * Not `pid`: pids are not monotonic (macOS hands out reused low numbers, so a process spawned a
 * second ago sits nowhere near the top of a pid sort), and not the quick search either — only `name`
 * and `user` are searchable and every `sleep` shares a name. Start time is the one column on which
 * "the newest process" is a well-defined query, which is the same reason the kill command uses it as
 * its identity discriminator.
 */
async function revealNewest(page: Page): Promise<void> {
  const header = page.locator(`${PANEL} .sc-grid-header .sc-cell[data-col="startTime"]`);
  await header.click(); // ascending
  await header.click(); // descending
}

/**
 * A process of our own to kill, with a promise that settles when it dies.
 *
 * The `exit` EVENT, not `exitCode`: a child terminated by a signal reports `exitCode === null` and
 * sets `signalCode` instead, and `killed` is only true when *this* process called `kill()`. Polling
 * `exitCode` therefore never observes a successful kill — it reads exactly the same as a kill that
 * never happened.
 */
function spawnVictim(): { child: ChildProcess; dead: Promise<void> } {
  const child = spawn('sleep', ['300'], { stdio: 'ignore' });
  const dead = new Promise<void>((resolve) => {
    child.once('exit', () => {
      resolve();
    });
  });
  return { child, dead };
}

test('both kill actions render in the view toolbar, and are DISABLED with nothing selected', async ({
  page,
}) => {
  // `selection: {min: 1}` is a metadata declaration with no app code behind it. Were the framework to
  // stop honouring it, both buttons would be live with no subject and the fan-out would submit
  // nothing — a control that looks ready and does nothing.
  await boot(page);
  const kill = page.locator(`${TOOLBAR} [data-action="kill-process"]`);
  const force = page.locator(`${TOOLBAR} [data-action="force-kill-process"]`);

  await expect(kill).toBeVisible();
  await expect(force).toBeVisible();
  await expect(kill).toBeDisabled();
  await expect(force).toBeDisabled();
});

test('selecting a row enables them', async ({ page }) => {
  await boot(page);
  // Sort on `startTime` FIRST, so there is a stable row to click.
  //
  // The default sort is `cpuPercent` descending, which re-orders on every sample tick — and the
  // processes panel in this layout gives the grid a ~62px body, about two visible rows. Clicking "the
  // row at visual position 1" there is a race against the pool: measured, the element Playwright
  // resolved was retired mid-click and the retry found a hidden one, for the full 60s timeout. Pinning
  // the row's `data-key` instead only swapped the failure — the process it named had exited.
  //
  // Start time does not move, so row 1 stays row 1. Which row is selected does not matter here; that
  // ANY row selects does. (#166 taught the same lesson one level down: a pooled row is identified by
  // its key, never by where it sits.)
  await revealNewest(page);
  // WAIT for the top row to STOP MOVING, which is the property the click actually needs.
  //
  // Sorting is a SUBSCRIBE_UPDATE, so clicking the header only asks: until the server's window lands,
  // the grid still holds the `cpuPercent` order this test sorted away from, and row 1 is the moving
  // target again (review). Asserting the rendered start times are ordered would test the formatter;
  // asserting the same row is still row 1 half a second later tests exactly the thing that makes the
  // click safe — and it is false under `cpuPercent`, which re-orders every sample tick.
  let previousTop: string | null = null;
  await expect
    .poll(
      async () => {
        const key = await row(page, 1).getAttribute('data-key');
        const settled = key !== null && key === previousTop;
        previousTop = key;
        return settled;
      },
      { timeout: 20_000, intervals: [500] }
    )
    .toBe(true);
  await row(page, 1).click();
  await expect(page.locator(`${TOOLBAR} [data-action="kill-process"]`)).toBeEnabled();
  await expect(page.locator(`${TOOLBAR} [data-action="force-kill-process"]`)).toBeEnabled();
});

test('every row carries the row-inline Kill affordance', async ({ page }) => {
  // The row-scope half, and the first bundled app to render one at all (#150).
  //
  // The related trap is caught one level earlier than I first assumed: declaring `selection` on a
  // row-inline action is a PUBLISH error ("a 'row-inline' action may not declare 'selection' (it acts
  // on its own row)"), so the server refuses the document rather than the client silently dropping
  // the action. Verified by mutation — the monolith will not boot. What this test covers is the other
  // half: that a document which publishes cleanly actually renders the affordance.
  await boot(page);
  // `:visible`, because during the first render pass a pooled cell can momentarily hold a hidden
  // leftover button as well. `.first()` would have hidden that from the assertion; this pins the
  // stronger claim — exactly one affordance is PRESENTED, and it is the declared action.
  const affordance = row(page, 1).locator('.sc-inline-affordance:visible');
  await expect(affordance).toHaveCount(1);
  await expect(affordance).toHaveAttribute('aria-label', 'Kill');
});

test('Force Kill asks first, names the count, and Cancel submits nothing', async ({ page }) => {
  // §9b's confirm gating a bulk fan-out. The count comes from `{selection.count}`, resolved by
  // LOOKUP at invoke time — a placeholder that silently resolved to nothing would put a question the
  // author never wrote in front of an irreversible action.
  // On our own process, for the same reason as the test below: if the confirm ever regressed, this
  // spec would submit rather than gate, and it must not be pointed at a stranger's process when it
  // does.
  const { child } = spawnVictim();
  try {
    await boot(page);
    await revealNewest(page);
    const victimRow = page.locator(`${PANEL} .sc-row[data-key="${String(child.pid)}"]`);
    await expect(victimRow).toHaveCount(1, { timeout: 20_000 });
    await victimRow.click();
    await page.locator(`${TOOLBAR} [data-action="force-kill-process"]`).click();

    const dialog = page.locator('.sc-confirm-action');
    await expect(dialog).toBeVisible();
    await expect(dialog.locator('.sc-confirm-action-message')).toContainText('1 process(es)');

    await dialog.getByRole('button', { name: 'Cancel' }).click();
    await expect(dialog).toBeHidden();
  } finally {
    child.kill('SIGKILL');
  }
});

test('plain Kill does NOT ask — only the irreversible one gates', async ({ page }) => {
  // The other direction, and it needs its own test: a confirm on BOTH would pass the confirm test
  // above while quietly making the survivable signal cost two clicks, and a confirm on NEITHER would
  // lose the gate without failing anything there.
  //
  // It acts on OUR OWN spawned process, not on visual row 1. An earlier version selected row 1 and
  // clicked Kill — which, since the grid defaults to cpuPercent descending, sent SIGTERM to whatever
  // the developer's busiest process happened to be, every time the suite ran. A test that is
  // destructive by accident is worse than no test: it passes.
  test.skip(process.platform === 'win32', 'POSIX signal semantics');
  const { child } = spawnVictim();
  try {
    await boot(page);
    await revealNewest(page);
    const victimRow = page.locator(`${PANEL} .sc-row[data-key="${String(child.pid)}"]`);
    await expect(victimRow).toHaveCount(1, { timeout: 20_000 });
    await victimRow.click();

    await page.locator(`${TOOLBAR} [data-action="kill-process"]`).click();
    await expect(page.locator('.sc-confirm-action')).toHaveCount(0);
  } finally {
    child.kill('SIGKILL');
  }
});

test('the toolbar Kill terminates the selected process and its row goes away', async ({ page }) => {
  // The round trip, and the only proof the command is serviced at all: metadata → per-row fan-out →
  // SWP command → SystemInfoPlugin → SIGTERM → the next sampler sweep drops the row.
  test.skip(process.platform === 'win32', 'POSIX signal semantics');
  const { child, dead } = spawnVictim();
  try {
    const pid = child.pid;
    expect(pid, 'the victim should have started').toBeDefined();
    await boot(page);
    await revealNewest(page);

    const victimRow = page.locator(`${PANEL} .sc-row[data-key="${String(pid)}"]`);
    await expect(victimRow).toHaveCount(1, { timeout: 20_000 });
    await victimRow.click();
    await page.locator(`${TOOLBAR} [data-action="kill-process"]`).click();

    // The process is really dead — a result payload only says the code path ran.
    await dead;
    // ...and the grid catches up on the next sweep.
    await expect(victimRow).toHaveCount(0, { timeout: 20_000 });
  } finally {
    child.kill('SIGKILL');
  }
});

test('the row-inline Kill terminates that row’s process', async ({ page }) => {
  // The row surface's own round trip. It binds the same `row.pid` + `row.startTime` as the toolbar
  // action but carries no `selection`, so it exercises a different resolution path to the same
  // command — the path an earlier slice of this framework left unwired.
  test.skip(process.platform === 'win32', 'POSIX signal semantics');
  const { child, dead } = spawnVictim();
  try {
    const pid = child.pid;
    expect(pid, 'the victim should have started').toBeDefined();
    await boot(page);
    await revealNewest(page);

    const victimRow = page.locator(`${PANEL} .sc-row[data-key="${String(pid)}"]`);
    await expect(victimRow).toHaveCount(1, { timeout: 20_000 });
    await victimRow.locator('.sc-inline-affordance').click();

    await dead;
    await expect(victimRow).toHaveCount(0, { timeout: 20_000 });
  } finally {
    child.kill('SIGKILL');
  }
});

/**
 * The path of the "you named an icon that does not exist" placeholder.
 *
 * Read from the generator's own output rather than transcribed: it is a 500-character string that
 * changes with any Phosphor bump, and a stale copy here would make the assertion below pass for the
 * wrong reason — comparing a rendered glyph against a path nothing renders can never match.
 */
const UNKNOWN_PATH = /export const UNKNOWN_ICON = '([^']+)'/.exec(
  readFileSync(
    new URL('../../../packages/components/src/gen/icons-builtin.ts', import.meta.url),
    'utf8'
  )
)?.[1];

test('the kill actions name icons the framework never registered, and they render (ADR-0030)', async ({
  page,
}) => {
  // The open set, at the only altitude that can prove it: a bundled application naming `prohibit`
  // and `skull` in metadata, with no pre-registration and no client release. Before ADR-0030 these
  // actions used `stop` and `close` — not because those were right (`close` means "dismiss", not
  // "terminate irreversibly") but because they were two of the twenty glyphs that existed.
  //
  // It also pins the LOAD ORDERING, which is the risk the lazy chunk introduces. These icons live in
  // a chunk fetched separately from the shell bundle, and the guarantee is that `interpret` awaits it
  // before any metadata-backed UI exists. If that ever regresses, this is what it looks like from
  // outside: the affordance is present and focusable, drawn as the placeholder.
  expect(UNKNOWN_PATH, 'the generated registry should expose its placeholder path').toBeTruthy();
  await boot(page);

  const glyph = (action: string) =>
    page.locator(`${TOOLBAR} [data-action="${action}"] svg path`).first();
  const kill = await glyph('kill-process').getAttribute('d');
  const force = await glyph('force-kill-process').getAttribute('d');

  expect(kill).toBeTruthy();
  expect(force).toBeTruthy();
  // Not the placeholder — the whole claim.
  expect(kill).not.toBe(UNKNOWN_PATH);
  expect(force).not.toBe(UNKNOWN_PATH);
  // ...and two DISTINCT glyphs. Both falling back would leave them equal, and an icon-only row
  // affordance whose glyph is shared with every other broken name has no identity at all.
  expect(kill).not.toBe(force);

  // The row-inline copy resolves the same name through the imperative renderer, which has its own
  // lookup. A lazy set that reached only the React tree would leave every grid row on the placeholder.
  const rowGlyph = await row(page, 1)
    .locator('.sc-inline-affordance:visible svg path')
    .first()
    .getAttribute('d');
  expect(rowGlyph).toBe(kill);
});
