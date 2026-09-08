import { expect, type Locator, type Page } from '@playwright/test';

/**
 * Open the panel-catalog dialog via the topbar "Add Panel" control (ADR-0022 slice 3 — the fixed
 * sidebar is gone; the catalog is a dialog, drawer-right by default). Returns the catalog list
 * locator. No-op if the dialog is already open.
 */
export async function openCatalog(page: Page): Promise<Locator> {
  const dialog = page.locator('.sc-catalog-dialog');
  if (!(await dialog.isVisible())) {
    await page.getByRole('button', { name: 'Add Panel' }).click();
    await dialog.waitFor();
  }
  return dialog;
}

/**
 * Close the catalog dialog if open — the drawer overlays the dock's right edge (no mask), so specs
 * close it before asserting on panel content or scanning surfaces.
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

/** Add (or re-focus) a panel by its catalog entry id via the dialog, then close it. */
export async function openPanel(page: Page, panelId: string): Promise<void> {
  const dialog = await openCatalog(page);
  await dialog.locator(`[data-panel="${panelId}"]`).click();
  await closeCatalog(page);
}

/** Add (or re-focus) a panel by its catalog title via the dialog, then close it. */
export async function openPanelByTitle(page: Page, title: string): Promise<void> {
  const dialog = await openCatalog(page);
  await dialog.locator('.sc-catalog-item', { hasText: title }).click();
  await closeCatalog(page);
}

// Re-export so specs can keep a single import site if they wish.
export { expect };

/** Pick an option in a topbar theme dropdown (#110): open the labeled select, click the option. */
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
 * The two apps' e2e helper modules are deliberately separate, so this MIRRORS
 * `dev-harness/e2e/fixtures.ts` — the control it drives is framework chrome, identical in both, and
 * a change to one belongs in the other. Only the retry budget differs, because the two suites have
 * different test timeouts.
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
  // costs at most 2+3+5s plus the pause, so 5 attempts is ~55s — under the 60s this spec type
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
      if (attempt >= 4) {
        throw error;
      }
      await page.waitForTimeout(500);
    }
  }
}
