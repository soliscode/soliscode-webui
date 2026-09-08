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
 * Link `sinkPanelId`'s panel to the panel titled `sourcePanelTitle`, through the header control
 * (ADR-0031). The two apps' e2e helper modules are deliberately separate, so this mirrors
 * `dev-harness/e2e/fixtures.ts` — the control it drives is framework chrome, identical in both.
 *
 * Driving the real control rather than the store is the point: the feature is "the user can say
 * which panel this one follows", and a helper reaching past the control would test everything but.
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

  // The candidate list is a SNAPSHOT taken when the list opens — it is built from the window
  // registry mirror at render. A cross-window source therefore only appears once this window has
  // received the other's fragment, and reopening is what re-reads it. So: open, look briefly, and
  // if the source is not there yet, close and try again. (Waiting with the list already open does
  // not help, which is what a 60s timeout on an open dropdown demonstrated.)
  const trigger = page
    .locator(`[data-panel-header="${sinkPanelId}"] [data-action="chrome.link-panel"]`)
    .first();
  // The VISIBLE dropdown: antd keeps a closed popup mounted, so `.last()` can resolve to a stale
  // hidden one once a test opens this list more than once.
  const list = page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)');
  const option = list.getByText(sourcePanelTitle, { exact: false }).first();
  for (let attempt = 0; ; attempt += 1) {
    await trigger.click();
    try {
      await option.click({ timeout: 5_000 });
      return;
    } catch (error) {
      if (attempt >= 5) {
        throw error;
      }
      await page.keyboard.press('Escape');
      await list.waitFor({ state: 'hidden', timeout: 5_000 }).catch(() => undefined);
    }
  }
}
