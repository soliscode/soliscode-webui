import { expect, test, linkPanelTo, openPanels } from './fixtures';

/**
 * The framework's panel-event log (ADR-0032 §5, #176 slice 4).
 *
 * Everything here needs the real thing. The log is an ORDINARY panel — that is the design decision
 * being tested — so what proves it is that it opens from the catalog, mints an instance id, grows a
 * header with the link controls, and keeps recording while it is not the panel you are looking at.
 * None of that exists in a unit harness, where a panel is a function call.
 */

const log = '[data-sc-panel="chrome.event-log"]';

/** Bring a panel's tab forward — the log is keep-alive, so an inactive one is mounted but behind. */
async function focus(page: import('@playwright/test').Page, title: string): Promise<void> {
  await page
    .locator('.sc-panel-tab', { hasText: title })
    .locator('.dv-default-tab-content')
    .click();
}

test('the log records what a followed panel emits — including while hidden behind another tab', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'chrome.event-log');

  // The log FOLLOWS Prices. Prices declares `emits`, but that is not why this works: since slice 2
  // every table view emits a framework panel event, and the log consumes it by construction.
  await linkPanelTo(page, 'chrome.event-log', 'Prices');

  // Prices forward — which puts the log BEHIND it. This is the workflow the panel exists for: you
  // watch the panel you are debugging, not the log. It is also the case a non-keep-alive panel gets
  // wrong, by being unmounted here and recording nothing.
  await focus(page, 'Prices');
  // The log is now BEHIND Prices — present in the DOM, and not visible. Both halves are asserted,
  // and the first is the one that bites: dockview's default renderer (`onlyWhenVisible`) DETACHES a
  // hidden panel's element, while `keepMounted` (`renderer: 'always'`) keeps it attached and merely
  // `visibility: hidden`. Dropping the log from `panelHasLinking` fails HERE, at the count of 1.
  //
  // Note what this does NOT claim. Verified against dockview-core 6.6.1: `onlyWhenVisible` removes
  // the element but never disposes the panel's content, so the log would keep recording either way.
  // Recording-while-hidden is real and asserted below; `keepMounted` is not what makes it true, and
  // a test that said otherwise would pass with the line deleted. (#178 — two comments in the shell
  // and the layout controller still assert the tear-down that does not happen.)
  await expect(page.locator(log)).toHaveCount(1);
  await expect(page.locator(log)).not.toBeVisible();
  const rows = page.locator('[data-sc-panel="panel.prices"] .sc-grid-body .sc-row');
  await expect.poll(() => rows.count(), { timeout: 15_000 }).toBeGreaterThan(1);
  const first = (await rows.nth(0).locator('[data-col="symbol"]').textContent())?.trim();
  const second = (await rows.nth(1).locator('[data-col="symbol"]').textContent())?.trim();
  expect(first).not.toBe(second);

  // Three selections, and the middle one returns to a row already visited: the log must list three
  // entries, not two. An event is not a state — a repeat is the whole point of the delivery class.
  await rows.nth(0).locator('[data-col="symbol"]').click();
  await rows.nth(1).locator('[data-col="symbol"]').click();
  await rows.nth(0).locator('[data-col="symbol"]').click();

  await focus(page, 'Panel Events');
  const logRows = page.locator(`${log} .sc-grid-body .sc-row`);
  const ofType = (type: string) =>
    page.locator(`${log} .sc-grid-body .sc-row:has([data-col="type"]:text-is("${type}"))`);

  // SIX rows for three clicks, and that is the design: the log lists everything arriving on the
  // panel's channel. Prices declares an `fdc3.instrument` emit AND, since slice 2, emits the
  // framework panel event — and seeing both is what separates "the source never emitted" from "the
  // sink's reaction did not match", which is the whole reason this panel exists. Asserting only the
  // framework events would pass against a log that silently dropped the declared broadcast.
  await expect.poll(() => logRows.count(), { timeout: 15_000 }).toBe(6);
  await expect(ofType('chrome.panel.selection')).toHaveCount(3);
  await expect(ofType('fdc3.instrument')).toHaveCount(3);

  // Newest first, and the ORDER carries the meaning: first → second → first.
  await expect(ofType('chrome.panel.selection').nth(0).locator('[data-col="row"]')).toContainText(
    first ?? ''
  );
  await expect(ofType('chrome.panel.selection').nth(1).locator('[data-col="row"]')).toContainText(
    second ?? ''
  );
  // The declared broadcast renders its own payload — an empty cell here is the failure that made
  // the framework event look like the only thing on the wire.
  await expect(ofType('fdc3.instrument').nth(0).locator('[data-col="row"]')).toContainText(
    first ?? ''
  );
  // The origin is named by TITLE, not by panel id.
  await expect(logRows.nth(0).locator('[data-col="source"]')).toHaveText('Prices');
  await expect(page.locator(`${log} [data-testid="event-log-footer"]`)).toContainText('6 events');
});

test('the log is offered DISABLED as a source: it consumes, it does not emit', async ({ page }) => {
  // One-directional linkability without a panel-id list (ADR-0032 §4): the log is offered everywhere
  // as a sink and disabled everywhere as a source, both falling out of the type-set intersection.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'chrome.event-log');

  await page
    .locator('.sc-panel-tab', { hasText: 'Prices' })
    .locator('.dv-default-tab-content')
    .click();
  await page
    .locator('[data-panel-header="panel.prices"] [data-action="panel-header-overflow"]')
    .first()
    .click();
  await page.locator('[data-submenu="Link to panel by name"]').click();
  await expect(
    page.getByRole('menuitem', { name: 'Panel Events (emits nothing to follow)', exact: false })
  ).toBeVisible({ timeout: 15_000 });
});
