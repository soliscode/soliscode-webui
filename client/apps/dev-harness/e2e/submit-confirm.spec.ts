import { expect, test, openPanels } from './fixtures';

// ADR-0029 slice 4: a `mode: "submit"` row action submits with NO form, behind a `confirm` whose
// placeholders are interpolated from the row it was invoked on. This is the first bundled action that
// exercises submit mode at all — every command action before it opened a form.
test('a submit-mode row action confirms with interpolated text, then submits without a form', async ({
  page,
}) => {
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-grid')).toBeVisible();
  await expect(page.locator('.sc-row[data-key="SIM00000"]')).toHaveCount(1, { timeout: 15_000 });

  await page.locator('.sc-row[data-key="SIM00000"] .sc-cell').first().click({ button: 'right' });
  await page.locator('.sc-row-menu [data-action="row-order-now"]').click();

  // The confirm names the ROW it was invoked on — `{row.key}` resolved by lookup, not evaluated.
  const confirm = page.locator('.sc-confirm-action');
  await expect(confirm).toBeVisible();
  await expect(confirm.locator('.sc-confirm-action-message')).toContainText('Buy 1 SIM00000 at ');
  // No form: submit mode binds everything, so there is nothing to collect.
  await expect(page.getByRole('spinbutton')).toHaveCount(0);

  await confirm.locator('[data-confirm-action="run"]').click();

  // The gate closes and the command goes. A SUCCESSFUL submit is silent by design — the data reports
  // it — so this asserts only what this action can prove; the refusal test below is the one that
  // proves a command actually reached the server.
  await expect(page.locator('.sc-confirm-action')).toHaveCount(0);
  await expect(page.getByRole('spinbutton')).toHaveCount(0);
});

test("a refused submit reports the server's FIELD error, which no form exists to show", async ({
  page,
}) => {
  // The proof that the command really went, and the one thing a form-less submit could previously not
  // say: `cmd.order` rejects over the position limit with a field error on `qty`, and with no form to
  // attach it to it used to be dropped — the user was told "rejected" while the reason sat in the
  // reply. Slice 4 flattens every field error into the notification.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00002"]')).toHaveCount(1, { timeout: 15_000 });

  await page.locator('.sc-row[data-key="SIM00002"] .sc-cell').first().click({ button: 'right' });
  await page.locator('.sc-row-menu [data-action="row-order-refused"]').click();
  await page.locator('.sc-confirm-action [data-confirm-action="run"]').click();

  await openPanels(page, 'panel.sc-notifications');
  await expect(page.getByText(/exceeds the position limit/).first()).toBeVisible({
    timeout: 15_000,
  });
});

test('cancelling the confirm submits nothing', async ({ page }) => {
  // Cancelled against the REFUSED action deliberately: its submission is the one that would leave a
  // trace. Cancelling the silent "Buy 1 now" would prove nothing — asserting "no dialog, no form"
  // afterwards passes just as well if Cancel had submitted, because the dialog closes either way.
  await page.goto('/shell.html');
  await expect(page.getByTestId('state')).toHaveText('connected');

  // Sample the refusals ALREADY present BEFORE anything is invoked. Notification history is
  // per-principal and server-side (#51), so it survives the per-test workspace reset and a sibling
  // test's rejection is still here — asserting zero would fail for a reason unrelated to Cancel.
  // Sampling after the cancel would be worse still: a rejection that had already arrived would be
  // counted into the baseline and the test would pass while Cancel submitted.
  await openPanels(page, 'panel.sc-notifications');
  const refusals = page.getByText(/exceeds the position limit/);
  const before = await refusals.count();

  await openPanels(page, 'panel.prices');
  await expect(page.locator('.sc-row[data-key="SIM00001"]')).toHaveCount(1, { timeout: 15_000 });

  await page.locator('.sc-row[data-key="SIM00001"] .sc-cell').first().click({ button: 'right' });
  await page.locator('.sc-row-menu [data-action="row-order-refused"]').click();
  await expect(page.locator('.sc-confirm-action')).toBeVisible();

  // Cancel is the answer that does nothing — a confirm exists because the command is worth pausing
  // over, so the accidental outcome has to be the harmless one.
  await page.locator('.sc-confirm-action button', { hasText: 'Cancel' }).click();
  await expect(page.locator('.sc-confirm-action')).toHaveCount(0);
  await expect(page.getByRole('spinbutton')).toHaveCount(0); // and no form either

  // Back to the notifications panel to count under the SAME conditions the baseline was taken in:
  // panels are dock tabs, so switching to the grid took the notification rows out of the DOM, and a
  // count taken there measures which tab is showing rather than what was submitted.
  await page.waitForTimeout(3000); // a submitted order is refused in well under this
  await openPanels(page, 'panel.sc-notifications');
  await expect(refusals).toHaveCount(before);
});
