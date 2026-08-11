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
  await page.getByLabel(axis).locator('..').click();
  await page
    .locator('.ant-select-dropdown:visible .ant-select-item-option')
    .filter({ hasText: new RegExp(`^${option}$`) })
    .first()
    .click();
}
