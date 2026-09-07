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
  const res = await request.post('http://localhost:8080/dev/workspace/reset');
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
      await dismissToasts(page); // the topbar control sits under the toast anchor too
      await addPanel.click();
    }
    await dialog.waitFor();
  }
  return dialog;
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
 * Link `sinkPanelTitle`'s panel to `sourcePanelTitle`'s, through the header control (ADR-0031).
 *
 * `chrome.link-panel` is pinned into every panel header, so the dropdown is on the header itself
 * rather than in the overflow. Driving the real control rather than the store is the point: the whole
 * feature is "the user can say which panel this one follows", and a helper that reached past the
 * control would test everything except that.
 */
export async function linkPanelTo(
  page: import('@playwright/test').Page,
  sinkPanelId: string,
  sourcePanelTitle: string
): Promise<void> {
  // Bring the sink's tab forward first. Linked panels are keep-alive, so an INACTIVE panel's header
  // is mounted but sits behind the active one — a selector finds it, a click cannot reach it. A user
  // reaching for a panel's own control brings that panel forward anyway, so this is the real gesture
  // rather than a workaround.
  const tab = page
    .locator('.sc-panel-tab')
    .filter({ has: page.locator(`[data-testid="popout-${sinkPanelId}"]`) });
  await tab.locator('.dv-default-tab-content').click();

  await page
    .locator(`[data-panel-header="${sinkPanelId}"] [data-action="chrome.link-panel"]`)
    .first()
    .click();
  await page
    .locator('.ant-select-dropdown')
    .last()
    .getByText(sourcePanelTitle, { exact: false })
    .first()
    .click();
}
