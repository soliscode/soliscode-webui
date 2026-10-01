import { MONOLITH_BASE } from './gateway.js';

import {
  type APIRequestContext,
  type Locator,
  type Page,
  test as base,
  expect,
} from '@playwright/test';

// The suite runs one worker sharing a single monolith server AND one synthetic principal (see
// playwright.config header), so ANY user state a spec persists — the autosaved workspace layout, a saved
// user theme, a settings write — leaks into the next test, and (because `reuseExistingServer` keeps a
// local server across suite runs) into the next RUN: #105 was a leftover user theme breaking the theme
// editor's read-only assertion. The dev-only reset clears all three user-scoped stores (workspaces, user
// themes, settings) around EVERY test. `auto: true` runs it without any per-spec wiring.
async function resetWorkspace(request: APIRequestContext): Promise<void> {
  const res = await request.post(`${MONOLITH_BASE}/dev/workspace/reset`);
  if (!res.ok()) {
    throw new Error(`workspace reset failed: ${String(res.status())}`);
  }
}

export const test = base.extend<{
  // A valueless auto-fixture: `void` is the Playwright idiom for "provides no fixture value, runs for
  // its side effect (the reset)". The lint rule dislikes `void` as a property type, but it's correct here.
  // eslint-disable-next-line @typescript-eslint/no-invalid-void-type
  workspaceReset: void;
}>({
  workspaceReset: [
    async ({ request }, use) => {
      // Reset before the test (clean start) AND after (clear this test's own autosaves before the page's
      // WebSocket is fully torn down), so an in-flight fire-and-forget autosave can never leak forward.
      await resetWorkspace(request);
      await use();
      await resetWorkspace(request);
    },
    { auto: true },
  ],
});

export { expect };

/**
 * Open the panel-catalog dialog via the topbar "Add Panel" control (ADR-0022 slice 3 — the fixed
 * sidebar is gone; the catalog is a dialog, drawer-right by default). Returns the catalog list
 * locator so specs can assert on the panel inventory. No-op if the dialog is already open.
 */
export async function openCatalog(page: Page): Promise<Locator> {
  const dialog = page.locator('.sc-catalog-dialog');
  if (!(await dialog.isVisible())) {
    const addPanel = page.getByRole('button', { name: 'Add Panel' });
    try {
      await addPanel.click({ timeout: 5_000 });
    } catch {
      // TWO things sit over this topbar control, and the recovery has to clear both. Toasts anchor
      // top-right, over it. And a DRAWER — this catalog mid-close, or the settings dialog — keeps an
      // `.ant-drawer-body` that eats pointer events while `.sc-catalog-dialog` already reports
      // hidden, so the visibility check above passes and the click is then blocked for the rest of
      // the test's budget. Only the toast half existed, so a drawer interception timed out the whole
      // spec with "subtree intercepts pointer events" — observed on three unrelated specs once the
      // machine was slow enough for the close animation to still be running.
      await dismissToasts(page);
      await closeAnyDrawer(page);
      // Bounded, so a click that still cannot land fails HERE with its own message rather than
      // consuming the test timeout and reporting as whatever the spec was doing next.
      await addPanel.click({ timeout: 10_000 });
    }
    await dialog.waitFor();
  }
  return dialog;
}

/**
 * Close any open drawer and WAIT for it to be gone — including its closing animation.
 *
 * `.ant-drawer-open` is removed when the drawer starts closing, but the mask and body linger for the
 * transition, still intercepting. So this waits on the drawer element itself rather than on the
 * `-open` class, which is the distinction that makes it worth a helper.
 */
async function closeAnyDrawer(page: Page): Promise<void> {
  const body = page.locator('.ant-drawer-body');
  if ((await body.count()) === 0) {
    return;
  }
  await page.keyboard.press('Escape');
  await body
    .first()
    .waitFor({ state: 'hidden', timeout: 5_000 })
    .catch(() => undefined);
}

/**
 * Close the catalog dialog if open. The drawer has no mask but overlays the dock's right edge, so
 * specs close it before interacting with panel content. Prefers the drawer's close affordance;
 * falls back to Escape (a floating catalog).
 */
export async function closeCatalog(page: Page): Promise<void> {
  const dialog = page.locator('.sc-catalog-dialog');
  if (!(await dialog.isVisible())) {
    return;
  }
  const closeButton = page.locator(
    '.ant-drawer-open .ant-drawer-close, .ant-modal .ant-modal-close'
  );
  if ((await closeButton.count()) > 0) {
    await closeButton.first().click();
  } else {
    await page.keyboard.press('Escape');
  }
  await dialog.waitFor({ state: 'hidden' });
}

/**
 * Dismiss any toast notifications. The toast stack anchors top-right — exactly over the catalog
 * drawer — and while the (parked) mouse hovers it, auto-dismiss is paused, so a toast can block
 * drawer clicks indefinitely. Move the mouse off first so close clicks land and timers resume.
 */
export async function dismissToasts(page: Page): Promise<void> {
  await page.mouse.move(0, 0);
  const closes = page.locator('.ant-notification-notice-close');
  for (let i = (await closes.count()) - 1; i >= 0; i -= 1) {
    await closes
      .nth(i)
      .click({ timeout: 2_000 })
      .catch(() => undefined);
  }
  await page
    .locator('.ant-notification-notice')
    .first()
    .waitFor({ state: 'hidden', timeout: 5_000 })
    .catch(() => undefined);
}

/** Add the given panels via the catalog dialog (the retired sidebar's click-to-open path), then close it. */
export async function openPanels(page: Page, ...panelIds: string[]): Promise<void> {
  const dialog = await openCatalog(page);
  for (const id of panelIds) {
    const item = dialog.locator(`[data-panel="${id}"]`);
    try {
      await item.click({ timeout: 5_000 });
    } catch {
      await dismissToasts(page); // a toast stack was overlaying the drawer — clear it and retry
      await item.click();
    }
  }
  await closeCatalog(page);
}

/**
 * Pick an option in a topbar theme dropdown (#110 — the pinned theme/density controls are antd
 * Selects): open the labeled select, click the option in its portalled dropdown.
 */
export async function pickTheme(
  page: Page,
  axis: 'Color theme' | 'Density',
  option: string
): Promise<void> {
  // Scoped to the pin strip (the Settings dialog renders the SAME labeled widget) and to THIS
  // widget's own popup via aria-controls — a global :visible dropdown match would grab whichever
  // select happens to be open. Option matched literally (regex metachars escaped).
  const combo = page.locator('[data-topbar-pins]').getByLabel(axis, { exact: true });
  await combo.click();
  const listId = await combo.getAttribute('aria-controls');
  await page
    .locator(`.ant-select-dropdown:has([id="${listId ?? ''}"]) .ant-select-item-option`)
    .filter({ hasText: new RegExp(`^${option.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`) })
    .first()
    .click();
}

/**
 * Link `sinkPanelId`'s panel to the panel titled `sourcePanelTitle`, BY NAME (#173).
 *
 * The by-name route is `chrome.link-panel-from-list`, which is `available` rather than pinned — so
 * it lives in the panel header's overflow menu and renders there as a SUBMENU, not as the header
 * dropdown it used to be. The pinned `chrome.link-panel` button is now the pick gesture: clicking it
 * here would start a modal pick mode and leave it running.
 *
 * The candidate list is a SNAPSHOT taken when the submenu opens, built from the window registry
 * mirror at render, so a cross-window source appears only once this window has the other's fragment.
 * Reopening is what re-reads it; waiting on an already-open list cannot help.
 */
export async function linkPanelTo(
  page: Page,
  sinkPanelId: string,
  sourcePanelTitle: string
): Promise<void> {
  // Bring the sink's tab forward first: linked panels are keep-alive, so an inactive panel's header
  // is mounted but sits behind the active one — a selector finds it, a click cannot reach it.
  const tab = page
    .locator('.sc-panel-tab')
    .filter({ has: page.locator(`[data-testid="popout-${sinkPanelId}"]`) });
  await tab.locator('.dv-default-tab-content').click();

  const overflow = page
    .locator(`[data-panel-header="${sinkPanelId}"] [data-action="panel-header-overflow"]`)
    .first();
  const submenu = page.locator('[data-submenu="Link to panel by name"]');
  const option = page.getByRole('menuitem', { name: sourcePanelTitle, exact: false }).first();

  // EVERY step is bounded, and the arithmetic has to fit inside the test's own budget: an attempt
  // costs at most 2+3+5s plus the pause, so 3 attempts is ~33s — under the 30s this spec type
  // gets. An earlier version allowed 9, which exceeded the budget, so the loop could never reach
  // its own `throw` and a genuinely missing candidate surfaced as a bare "Test timeout exceeded"
  // instead of a Playwright error naming the submenu or the option. This helper is SETUP for the
  // linking, move, drag and restore specs, so that error is the one every future flake lands on.
  //
  // The submenu click is the one that must be bounded: an empty candidate list DISABLES that row,
  // and an unbounded click on a disabled element waits out the whole budget rather than retrying.
  // Empty is the honest state for a cross-window source whose fragment has not arrived — the list
  // is a snapshot taken when the menu opens, so the answer is to close and look again.
  for (let attempt = 0; ; attempt += 1) {
    await overflow.click({ timeout: 2_000 });
    try {
      await submenu.click({ timeout: 3_000 });
      await option.click({ timeout: 5_000 });
      return;
    } catch (error) {
      // Close the menu on EVERY exit, the failing one included: a menu left open covers the header
      // the next step needs, and a helper that throws mid-interaction should not also leave the UI
      // in a state the next test inherits.
      await page.keyboard.press('Escape');
      await page.keyboard.press('Escape');
      if (attempt >= 2) {
        throw error;
      }
      await page.waitForTimeout(500);
    }
  }
}
