import { expect, test } from './fixtures';

// ADR-0005 leader fallback (M2.58, #58): with `?fallback` forcing the no-SharedWorker path, two
// tabs in ONE browser context elect a leader over navigator.locks, share a single leader-owned
// session over BroadcastChannel('swp-bus'), and survive killing the leader tab — the follower
// promotes, resumes the session (takeover handoff), and its data keeps flowing. This is the
// ADR's obligation to test the fallback as a first-class path, on a real server + real browser primitives.

interface SwpHostDiag {
  mode: string;
  role: () => string;
}

declare global {
  interface Window {
    __swpHost?: SwpHostDiag;
  }
}

test('two fallback tabs share one leader-elected session; killing the leader promotes the follower', async ({
  page,
  context,
}) => {
  // Tab 1: forced fallback; it should win the election and serve data as the leader.
  await page.goto('/?fallback');
  await expect(page.getByTestId('state')).toHaveText('connected');
  expect(await page.evaluate(() => window.__swpHost?.mode)).toBe('fallback');
  await expect.poll(() => page.evaluate(() => window.__swpHost?.role())).toBe('leader');
  await expect(page.getByTestId('total')).toHaveText('10000', { timeout: 15_000 });

  // Tab 2 (same context ⇒ same origin/partition ⇒ same swp-bus): a follower riding the
  // leader's session — its grid resolves through the bus, not a socket of its own.
  const follower = await context.newPage();
  await follower.goto('/?fallback');
  await expect.poll(() => follower.evaluate(() => window.__swpHost?.role())).toBe('follower');
  await expect(follower.getByTestId('state')).toHaveText('connected');
  await expect(follower.getByTestId('total')).toHaveText('10000', { timeout: 15_000 });
  const followerRows = follower.locator('.sc-grid-body .sc-row');
  await expect.poll(() => followerRows.count(), { timeout: 15_000 }).toBeGreaterThan(5);

  // Kill the leader tab. Its pagehide drains the leadership; the follower's queued lock request
  // grants, it re-attaches its own session behind the takeover barrier, seeds the cached
  // snapshot, and resumes.
  await page.close();
  await expect
    .poll(() => follower.evaluate(() => window.__swpHost?.role()), { timeout: 15_000 })
    .toBe('leader');
  await expect(follower.getByTestId('state')).toHaveText('connected', { timeout: 15_000 });
  // The takeover RESUMED the incumbent session (the cached snapshot's token was honoured) — a
  // fresh-session re-snapshot would also show 'connected', so pin the RESUMED verdict itself.
  await expect(follower.getByTestId('state')).toHaveAttribute('data-resumed', 'true');

  // The promoted tab's data plane is ALIVE: prices keep ticking into its grid.
  const before = await follower.locator('.sc-grid-body').textContent();
  await expect
    .poll(() => follower.locator('.sc-grid-body').textContent(), { timeout: 15_000 })
    .not.toBe(before);
});

test('a single fallback tab works standalone (the degenerate-leader rung)', async ({ page }) => {
  await page.goto('/?fallback');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect.poll(() => page.evaluate(() => window.__swpHost?.role())).toBe('leader');
  await expect(page.getByTestId('total')).toHaveText('10000', { timeout: 15_000 });

  // Live updates flow exactly as on the SharedWorker path.
  const before = await page.locator('.sc-grid-body').textContent();
  await expect
    .poll(() => page.locator('.sc-grid-body').textContent(), { timeout: 10_000 })
    .not.toBe(before);
});
