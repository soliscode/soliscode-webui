import { expect, test } from '@playwright/test';

// M6.21 (H5): hierarchical (tree) tables. The dev-harness `panel.tree` binds the static, deterministic
// `tree` backend table (two roots; a 2-level subtree under `a`) with `hierarchy { parentKey: "parent" }`.
// The server flattens the tree and streams membership; the grid renders a caret + depth indent in the
// first column and a caret toggle drives a full-state SUBSCRIBE_UPDATE. Exercised through the shell.
test('expands and collapses a server-flattened tree view', async ({ page }) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await page.locator('[data-panel="panel.tree"]').first().click();
  await expect(page.locator('.sc-grid')).toBeVisible();

  const rootA = page.locator('.sc-row[data-key="a"]');
  await expect(rootA).toHaveCount(1, { timeout: 15_000 });
  // Normalize to collapsed: the expand set autosaves to the workspace, so a prior run (or a retry
  // against a reused server) may restore `a` already expanded — collapse it before asserting baseline.
  if ((await page.locator('.sc-row[data-key="a-1"]').count()) > 0) {
    await rootA.locator('.sc-caret-toggle').click();
    await expect(page.locator('.sc-row[data-key="a-1"]')).toHaveCount(0, { timeout: 10_000 });
  }

  // Collapsed: only the two roots are visible (the subtree is excluded server-side).
  await expect(page.locator('.sc-row[data-key="b"]')).toHaveCount(1);
  await expect(page.locator('.sc-row[data-key="a-1"]')).toHaveCount(0);
  await expect(rootA.locator('.sc-caret-toggle')).toHaveText('▸'); // collapsed glyph

  // Expand root `a` → its children enter at depth 1; the grandchild stays hidden.
  await rootA.locator('.sc-caret-toggle').click();
  await expect(page.locator('.sc-row[data-key="a-1"]')).toHaveCount(1, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="a-2"]')).toHaveCount(1);
  await expect(rootA.locator('.sc-caret-toggle')).toHaveText('▾'); // expanded glyph
  await expect(page.locator('.sc-row[data-key="a-1-x"]')).toHaveCount(0);

  // Expand `a-1` → the grandchild enters at depth 2.
  await page.locator('.sc-row[data-key="a-1"] .sc-caret-toggle').click();
  await expect(page.locator('.sc-row[data-key="a-1-x"]')).toHaveCount(1, { timeout: 10_000 });

  // Collapse root `a` → the whole subtree (both children + the grandchild) leaves; the sibling remains.
  await rootA.locator('.sc-caret-toggle').click();
  await expect(page.locator('.sc-row[data-key="a-1"]')).toHaveCount(0, { timeout: 10_000 });
  await expect(page.locator('.sc-row[data-key="a-2"]')).toHaveCount(0);
  await expect(page.locator('.sc-row[data-key="a-1-x"]')).toHaveCount(0);
  await expect(page.locator('.sc-row[data-key="b"]')).toHaveCount(1);
  await expect(rootA.locator('.sc-caret-toggle')).toHaveText('▸'); // back to collapsed glyph
});
