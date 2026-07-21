import { expect, test } from './fixtures';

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

  await page.locator('[data-panel="panel.prices"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  const header = page.locator('.sc-panel-header[data-panel-header="panel.prices"]');
  await expect(header).toBeVisible();

  // The strip sits above the panel's view layout (and its view toolbar).
  const headerBox = await header.boundingBox();
  const toolbarBox = await page
    .locator('.sc-view-toolbar[data-view-toolbar="panel.prices/view0"]')
    .boundingBox();
  if (headerBox === null || toolbarBox === null) {
    throw new Error('expected both the panel header and the view toolbar to be laid out');
  }
  expect(headerBox.y).toBeLessThan(toolbarBox.y);

  // A guard evaluated against the panel context (panel.id) keeps the action visible here.
  await expect(header.locator('[data-action="panel-scoped-guard"]')).toBeVisible();

  // Fail-closed: a panel-scope guard on `selection.count` can never be satisfied — the panel context
  // carries no selection — so it stays disabled BEFORE and AFTER selecting a row.
  const needsSelection = header.locator('[data-action="panel-needs-selection"]');
  await expect(needsSelection).toBeDisabled();
  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click();
  await expect(page.locator('.sc-view-toolbar [data-action="prices-detail"]')).toBeEnabled();
  await expect(needsSelection).toBeDisabled();

  // An openPanel target dispatches from the panel header.
  await header.locator('[data-action="panel-open-order"]').click();
  await expect(page.locator('[data-sc-panel="panel.order"]')).toBeVisible();
});
