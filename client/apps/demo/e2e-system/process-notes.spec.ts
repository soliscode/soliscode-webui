import { type Page } from '@playwright/test';

import { expect, test } from './fixtures';
import { linkPanelTo } from '../e2e/helpers';

/**
 * #279 acceptance: the Process Notes panel is a `markdown` view (features/markdown-panel.md) over
 * `process-notes`, a virtual table whose `derive` builds Markdown from a process's fields with CEL string
 * `+`. Declared in metadata alone and rendered by the declared core type on the public panel contract
 * (ADR-0052, ADR-0054). Linked to Processes by a `resubscribe` consume, so selecting a process shows
 * THAT process's text, and selecting another replaces it.
 *
 * A process name may contain Markdown punctuation, so the heading is only counted, and the PID is read
 * from the paragraph's first code span, which the name (in the heading) cannot reach.
 */
const NOTES = '[data-sc-panel="panel.process-notes"]';
const PROCESSES = '[data-sc-panel="panel.processes"]';

async function show(page: Page, title: string, panel: string): Promise<void> {
  await page
    .locator('.sc-panel-tab', { hasText: title })
    .locator('.dv-default-tab-content')
    .click();
  await expect(page.locator(panel)).toBeVisible({ timeout: 15_000 });
}

/** Click a process row and read back the pid that was selected (rows reorder between samples). */
async function selectProcess(page: Page, index: number): Promise<string> {
  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row[data-key]`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(2);
  const cell = rows.nth(index).locator('[data-col="pid"]');
  await cell.scrollIntoViewIfNeeded();
  await cell.click();
  const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
  await expect(selected).toHaveCount(1);
  // The grid groups digits; the derived text is `string(pid)`, which does not.
  return ((await selected.locator('[data-col="pid"]').textContent()) ?? '').replace(/\D/g, '');
}

test('the Process Notes panel renders the selected process as Markdown, and re-selecting replaces it', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 20_000 });
  await expect(page.locator(`${PROCESSES} .sc-row[data-key]`).first()).toBeVisible({
    timeout: 20_000,
  });
  // Not in the first-run layout, so open it the way a user does.
  await page.getByRole('button', { name: /add panel/i }).click();
  await page.locator('[data-panel="panel.process-notes"]').click();
  const drawer = page.locator('.ant-drawer-content');
  if (await drawer.isVisible()) {
    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
  }
  const body = page.locator(`${NOTES} .sc-markdown`);
  await expect(body).toBeVisible({ timeout: 15_000 });
  await expect(page.locator(`${NOTES} .sc-panel-problem`)).toHaveCount(0);
  await expect(body).toHaveAttribute('role', 'document');
  await linkPanelTo(page, 'panel.process-notes', 'Processes');

  await show(page, 'Processes', PROCESSES);
  const first = await selectProcess(page, 0);
  expect(first).not.toBe('');
  await show(page, 'Process Notes', NOTES);
  // Rendered from the token stream: a real heading and code spans, never the raw Markdown source.
  const pid = body.locator('p code').first();
  await expect(pid).toHaveText(first, { timeout: 30_000 });
  await expect(body.locator('h3')).toHaveCount(1);
  await expect(body).not.toContainText('###');

  await show(page, 'Processes', PROCESSES);
  const second = await selectProcess(page, 1);
  test.skip(second === first, 'the grid re-sorted onto the same process; nothing to compare');
  await show(page, 'Process Notes', NOTES);
  await expect(pid).toHaveText(second, { timeout: 30_000 });
  await expect(body.locator('h3')).toHaveCount(1);
});
