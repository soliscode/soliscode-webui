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
 * A process name is live data and may contain anything, so every assertion is anchored on the derive's
 * own literals (`Process ` in the heading, `PID:` in the paragraph), never on the name.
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

/** The pid a row shows: the grid groups digits; the derived text is `string(pid)`, which does not. */
const digits = (text: string | null): string => (text ?? '').replace(/\D/g, '');

/**
 * Click a process row whose pid is not `not`, and read back the pid that was selected. Rows reorder
 * between samples, so the row is chosen by its pid and the selection is read after the click; a row that
 * moved under the click is retried rather than the comparison skipped.
 */
async function selectProcess(page: Page, not = ''): Promise<string> {
  const rows = page.locator(`${PROCESSES} .sc-grid-body .sc-row[data-key]`);
  await expect.poll(() => rows.count(), { timeout: 20_000 }).toBeGreaterThan(2);
  const selected = page.locator(`${PROCESSES} .sc-row.sc-selected`);
  for (let attempt = 0; attempt < 5; attempt++) {
    const pids = (await rows.locator('[data-col="pid"]').allTextContents()).map(digits);
    const target = pids.findIndex((pid) => pid !== '' && pid !== not);
    expect(target, `a row with a pid other than ${not}`).toBeGreaterThanOrEqual(0);
    const cell = rows.nth(target).locator('[data-col="pid"]');
    await cell.scrollIntoViewIfNeeded();
    await cell.click();
    await expect(selected).toHaveCount(1);
    const pid = digits(await selected.locator('[data-col="pid"]').textContent());
    if (pid !== not) {
      return pid;
    }
  }
  throw new Error(`could not select a process other than ${not}`);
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
  const first = await selectProcess(page);
  expect(first).not.toBe('');
  await show(page, 'Process Notes', NOTES);
  // Rendered from the token stream: a real heading whose text starts with the derive's literal `Process `
  // (a raw `### ` would precede it), and the PID as the code span of the paragraph that says `PID:`. Both
  // are anchored on the derive's own literals, never on the live process name, which may hold anything.
  const pid = body.locator('p', { hasText: 'PID:' }).locator('code').first();
  const heading = body.locator('h3').first();
  await expect(pid).toHaveText(first, { timeout: 30_000 });
  await expect(heading).toHaveText(/^Process /);

  await show(page, 'Processes', PROCESSES);
  const second = await selectProcess(page, first);
  expect(second).not.toBe(first);
  await show(page, 'Process Notes', NOTES);
  await expect(pid).toHaveText(second, { timeout: 30_000 });
  await expect(heading).toHaveText(/^Process /);
});
