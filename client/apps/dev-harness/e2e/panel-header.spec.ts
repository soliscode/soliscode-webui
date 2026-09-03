import { expect, test, openPanels } from './fixtures';

// ADR-0019 Phase B (B3c): the dev-harness prices PANEL declares four panel-scope actions. The panel-header
// surface renders them through LabeledAction as a strip above the panel's view layout (a panel-level
// content toolbar — see the ADR's 2026-07-20 placement amendment), honouring `chrome.panel-header.labelStyle`.
//
// The panel context is `{ app, panel }` with NO selection (a panel may host several views through a split),
// so a panel action that reaches for `selection.*` fails closed — proven here by `panel-needs-selection`
// staying disabled even after a row is selected.
test('panel header renders panel-scope actions over a selection-less panel context', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  const header = page.locator('.sc-panel-header[data-panel-header="panel.prices"]');
  await expect(header).toBeVisible();

  // The strip sits above the panel's view layout. Measured against the GRID, not against the view
  // toolbar: since #158 a one-view panel FOLDS its view toolbar into this header, and the folded strip
  // is `display: contents` — it has no box at all, so `boundingBox()` on it returns null and the y
  // comparison this spec used to make could not be made. It asserted a placement that no longer exists.
  const headerBox = await header.boundingBox();
  const gridBox = await page.locator('.sc-grid').boundingBox();
  if (headerBox === null || gridBox === null) {
    throw new Error('expected both the panel header and the grid to be laid out');
  }
  expect(headerBox.y).toBeLessThan(gridBox.y);

  // And the fold itself: the view's toolbar is INSIDE this header rather than a second strip below it.
  // Without this the assertion above would also pass on an unfolded layout, which is the state #158
  // replaced — a spec named for the header should notice if the fold silently comes undone.
  await expect(
    header.locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]')
  ).toHaveCount(1);

  // A guard evaluated against the panel context (panel.id) keeps the action visible here.
  await expect(header.locator('[data-action="panel-scoped-guard"]')).toBeVisible();

  // Fail-closed: a panel-scope guard on `selection.count` can never be satisfied — the panel context
  // carries no selection — so it stays disabled BEFORE and AFTER selecting a row.
  const needsSelection = header.locator('[data-action="panel-needs-selection"]');
  await expect(needsSelection).toBeDisabled();
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click();
  await expect(page.locator('.sc-view-toolbar [data-action="prices-detail"]')).toBeEnabled();
  await expect(needsSelection).toBeDisabled();

  // The non-primary `panel-settings` action lives in the header OVERFLOW menu (#70), not inline — it is
  // absent from the strip until the kebab opens it (the popover portals to <body>, so query it globally).
  await expect(header.locator('[data-action="panel-settings"]')).toHaveCount(0);
  await header.locator('[data-action="panel-header-overflow"]').click();
  await expect(page.locator('[data-action-overflow] [data-action="panel-settings"]')).toBeVisible();
  // Escape dismisses the overflow.
  await page.keyboard.press('Escape');
  await expect(page.locator('[data-action-overflow]')).toHaveCount(0);

  // An openPanel target dispatches from the panel header.
  await header.locator('[data-action="panel-open-order"]').click();
  await expect(page.locator('[data-sc-panel="panel.order"]')).toBeVisible();
});
