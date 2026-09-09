import { expect, test, openPanels } from './fixtures';
import type { Page } from '@playwright/test';

/**
 * Pick mode (ADR-0031 slice 5): press the link control, then CLICK the panel to follow.
 *
 * This is the gesture the feature was asked for, and almost none of it can be pinned below e2e: the
 * overlay's job is to sit over real geometry, and jsdom gives every element a 0×0 rect. A unit test
 * of the click handler can never reach a panel there, and passes with the guards deleted — verified
 * by mutation (see `app-shell.test.tsx`). What IS pinned at unit altitude is everything a window is
 * put through by someone ELSE's pick, plus the protocol and the target policy in `link-pick.test.ts`.
 *
 * This suite earned its keep before it ever went green. It found that the overlay's centred hint
 * swallowed every centre click, and — the one that mattered — that making the shell `inert` removes
 * it from `document.elementsFromPoint` entirely, so the original hit-test implementation could never
 * pick anything at all. Neither is visible from any other altitude.
 */

/** Press the sink's `Link to` button — one click, and pick mode is running (#173). */
async function startPick(page: Page, sinkPanelId: string): Promise<void> {
  const tab = page
    .locator('.sc-panel-tab')
    .filter({ has: page.locator(`[data-testid="popout-${sinkPanelId}"]`) });
  await tab.locator('.dv-default-tab-content').click();
  await page
    .locator(`[data-panel-header="${sinkPanelId}"] [data-action="chrome.link-panel"]`)
    .first()
    .click();
  await expect(page.getByTestId('pick-overlay')).toBeVisible({ timeout: 15_000 });
}

/**
 * Click a panel THROUGH the overlay — a real mouse click at a point, which is what makes this a hit
 * test rather than a locator call.
 *
 * Content when the panel is the visible one; otherwise its TAB. That is not a test convenience: a
 * linking panel is keep-alive, so an inactive one is mounted but hidden BEHIND the active panel and
 * a click at its centre lands on whatever is in front — which, during a pick started from that
 * panel's own header, is the sink itself. The tab is the only surface a background panel has, and
 * the reason `data-sc-panel-tab` exists.
 */
async function clickAt(page: Page, selector: string): Promise<void> {
  const box = await page.locator(selector).boundingBox();
  if (box === null) {
    throw new Error(`${selector} has no box`);
  }
  await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2);
}

/** Click a panel's TAB — the only surface a background panel has. */
const clickPanelTab = (page: Page, panelId: string): Promise<void> =>
  clickAt(page, `[data-sc-panel-tab="${panelId}"]`);

/** Click a panel's CONTENT — only meaningful for the panel currently visible in its group. */
const clickPanelContent = (page: Page, panelId: string): Promise<void> =>
  clickAt(page, `[data-sc-panel="${panelId}"]`);

const indicatorOf = (page: Page, panelId: string) =>
  page
    .locator('.sc-panel-tab')
    .filter({ has: page.locator(`[data-testid="popout-${panelId}"]`) })
    .locator('.sc-link-indicator');

test('pick on screen: press the control, click a panel, and the link is drawn', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  // The INTRA-window case, deliberately first: `windowBroadcast` excludes the sender, so a shell
  // that wired only the broadcast path ships a picker that works across windows and does nothing in
  // the one the user is looking at — which is the common case.
  await startPick(page, 'panel.prices');
  // The requesting window is in pick mode too: its own chrome is under the overlay and inert.
  await expect(page.locator('.sc-app-shell')).toHaveAttribute('inert', '');
  await expect(page.getByTestId('pick-overlay')).toHaveAttribute('role', 'dialog');

  await clickPanelTab(page, 'panel.watchlist');

  await expect(indicatorOf(page, 'panel.prices')).toHaveAccessibleName('Follows Watchlist', {
    timeout: 15_000,
  });
  // The mode ends on the pick — and the shell is interactive again. An `inert` that outlives the
  // overlay is a window that looks fine and answers nothing.
  await expect(page.getByTestId('pick-overlay')).toBeHidden();
  await expect(page.locator('.sc-app-shell')).not.toHaveAttribute('inert', '');
});

test('a content click resolves the VISIBLE panel, never the keep-alive one hidden behind it', async ({
  page,
}) => {
  // The failure this pins is silent and picks the wrong panel, which is the worst shape available.
  // A linking panel is keep-mounted (`renderer: 'always'`), and dockview hides a background one with
  // `visibility: hidden` — which PRESERVES its layout box. So the hidden panel's rect is exactly the
  // visible one's, geometry cannot separate them, and whichever is first in the DOM wins: panel OPEN
  // order, nothing to do with what is in front.
  //
  // Here Prices is opened first and Watchlist second, and the pick is started FROM Watchlist — so
  // Watchlist is in front, Prices is hidden behind it at the identical rect and earlier in the DOM.
  // A click in the middle must resolve Watchlist (the sink, refused as self-link), never Prices.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  await startPick(page, 'panel.watchlist');
  await clickPanelContent(page, 'panel.watchlist');

  await expect(page.getByTestId('pick-overlay')).toContainText('cannot follow itself', {
    timeout: 15_000,
  });
  // And emphatically NOT a link to the panel hidden behind the one that was clicked.
  await expect(indicatorOf(page, 'panel.watchlist')).toHaveCount(0);
});

test('the overlay Cancel ends the pick WITHOUT also picking the panel underneath it', async ({
  page,
}) => {
  // `document.elementsFromPoint` returns the whole hit stack, so a click on Cancel finds the button,
  // then the overlay, then whatever panel is beneath. Without the target guard this both cancels and
  // links — and the link would be to whichever panel the button happens to sit over, which is the
  // one in the middle of the screen. Unpinnable in jsdom; this is the only place it can fail.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  await startPick(page, 'panel.prices');
  await page.getByTestId('pick-cancel').click();

  await expect(page.getByTestId('pick-overlay')).toBeHidden({ timeout: 15_000 });
  await expect(page.locator('.sc-app-shell')).not.toHaveAttribute('inert', '');
  // No link, in either direction — the assertion that would catch the stray pick.
  await expect(indicatorOf(page, 'panel.prices')).toHaveCount(0);
  await expect(indicatorOf(page, 'panel.watchlist')).toHaveCount(0);
});

test('Escape ends the pick, and the shell is usable again', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  await startPick(page, 'panel.prices');
  // Document-level and on the claim stack: making the shell `inert` drops focus to `document.body`,
  // so a handler bound to the overlay would never see this key.
  await page.keyboard.press('Escape');

  await expect(page.getByTestId('pick-overlay')).toBeHidden({ timeout: 15_000 });
  await expect(indicatorOf(page, 'panel.prices')).toHaveCount(0);
  // Usable again, proven by DOING something rather than by an attribute: the pick can be restarted.
  await startPick(page, 'panel.prices');
  await page.keyboard.press('Escape');
  await expect(page.getByTestId('pick-overlay')).toBeHidden();
});

test('a source that cannot help THIS sink is refused where the click happened, with the reason', async ({
  page,
}) => {
  // The list disables such a candidate and says why; the overlay has no disabled state, so the
  // equivalent is refusing on the spot. Saying nothing would be the "silently doesn't link" failure
  // the disabled-with-reason rule exists to prevent, reintroduced on the other surface. Capability
  // is checkable in the window that clicked — the app model is the same everywhere — so it needs no
  // round trip.
  //
  // BOTH inert reasons are exercised, because ADR-0032 made them different facts and the intersection
  // is what separates them. `panel.tree` is a table, so since slice 2 it emits `chrome.panel.selection`
  // — it is NOT silent; it simply speaks a language `panel.prices` does not consume. `panel.candle-chart`
  // is chart-only, and emits nothing at all. A single assertion on either one passes against a
  // predicate that ignores the sink entirely.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.tree', 'panel.candle-chart', 'panel.watchlist');

  await startPick(page, 'panel.prices');
  await clickPanelTab(page, 'panel.tree');

  await expect(page.getByTestId('pick-overlay')).toContainText(
    'emits nothing this panel consumes',
    { timeout: 15_000 }
  );
  await expect(page.getByTestId('pick-overlay')).toBeVisible();

  await clickPanelTab(page, 'panel.candle-chart');
  await expect(page.getByTestId('pick-overlay')).toContainText('emits nothing to follow', {
    timeout: 15_000,
  });
  // Still picking — a refusal is not a cancellation, and the user has not been dropped out of the
  // mode they are halfway through.
  await expect(page.getByTestId('pick-overlay')).toBeVisible();
  await expect(indicatorOf(page, 'panel.prices')).toHaveCount(0);

  // The SINK itself is the other mis-click, and it takes a round trip: only the requester knows
  // which panel asked. It too refuses without ending the mode — a user who aimed badly should not
  // have to restart the pick, with the panel they wanted one click away under the overlay they
  // just lost.
  await clickPanelTab(page, 'panel.prices');
  await expect(page.getByTestId('pick-overlay')).toContainText('cannot follow itself', {
    timeout: 15_000,
  });
  await expect(page.getByTestId('pick-overlay')).toBeVisible();

  // …and after both refusals the pick still completes, from the same overlay — which is the whole
  // claim: a refusal informs, it does not eject.
  await clickPanelTab(page, 'panel.watchlist');
  await expect(indicatorOf(page, 'panel.prices')).toHaveAccessibleName('Follows Watchlist', {
    timeout: 15_000,
  });
});

test('a pick completes ACROSS windows: click in B, and the panel in A follows it', async ({
  page,
  context,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const target = await popupPromise;
  await target.waitForLoadState();
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  await startPick(page, 'panel.watchlist');
  await expect(target.getByTestId('pick-overlay')).toBeVisible({ timeout: 15_000 });

  // Clicked in B, on the panel's CONTENT — B's Prices is the visible panel there, so this is the
  // content branch of the hit test as well as the cross-window path. The reply is point-to-point
  // back to A, carrying an instance id only B could resolve.
  await clickPanelContent(target, 'panel.prices');

  await expect(indicatorOf(page, 'panel.watchlist')).toHaveAccessibleName('Follows Prices', {
    timeout: 15_000,
  });
  await expect(target.getByTestId('pick-overlay')).toBeHidden({ timeout: 15_000 });
  await expect(page.getByTestId('pick-overlay')).toBeHidden();
});

test('a pick reaches ANOTHER window, and that window can cancel it for the requester', async ({
  page,
  context,
}) => {
  // The dwell below spends 7s doing nothing, on top of boot, a popout and several 15s expectations.
  // `drag-failure-paths.spec.ts` raises its budget for the same reason (its lease is 15s).
  test.setTimeout(60_000);
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await openPanels(page, 'panel.prices', 'panel.watchlist');

  // Window B: move Prices out via the picker (a real user gesture — popup-safe).
  const popupPromise = context.waitForEvent('page');
  await page.locator('[data-testid="popout-panel.prices"]').click();
  const target = await popupPromise;
  await target.waitForLoadState();
  await expect(target.locator('.sc-panel-tab', { hasText: 'Prices' })).toBeVisible({
    timeout: 15_000,
  });

  // A pick started in A raises B's overlay off the broadcast…
  await startPick(page, 'panel.watchlist');
  const remote = target.getByTestId('pick-overlay');
  await expect(remote).toBeVisible({ timeout: 15_000 });
  // …as a REGION, not a dialog: B's user did not act, so B's focus is left where they put it.
  await expect(remote).toHaveAttribute('role', 'region');

  // B cancels. The requester honours the inbound `end` — a window-local dismissal would not even
  // hold, since a heartbeat installs into an empty slot and the overlay would return within 5s.
  await target.getByTestId('pick-cancel').click();
  await expect(remote).toBeHidden({ timeout: 15_000 });
  await expect(page.getByTestId('pick-overlay')).toBeHidden({ timeout: 15_000 });
  await expect(page.locator('.sc-app-shell')).not.toHaveAttribute('inert', '');
  // It stays gone — and this has to DWELL, not poll: `toBeHidden` resolves on its first successful
  // check, so a second one straight after the first proves nothing. Waiting past one heartbeat is
  // the whole assertion: a requester that had merely dropped its own overlay would still be beating,
  // and B's overlay would reinstall itself (a beat installs into an empty slot by design).
  await page.waitForTimeout(7_000);
  await expect(remote).toBeHidden();
  await expect(indicatorOf(page, 'panel.watchlist')).toHaveCount(0);
});
