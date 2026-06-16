import { expect, test } from '@playwright/test';

// M2 task 10 acceptance — the kill-and-resume perf gate (L9): after an abrupt connection loss the
// SharedWorker auto-reconnects and the server replays the resume buffer, so the grid is live again in
// well under 1s. The resume mechanism is unit+integration tested; this is the real end-to-end
// measurement. context.setOffline does not reliably drop a SharedWorker-owned socket, so we kill it
// via the worker's forceReconnect diagnostic (socket.close → backoff reconnect → HELLO.resume →
// RESUMED(CONTINUOUS) replay) — the same path a transient network drop takes.
test('reconnects and resumes the live grid in under 1s after the socket is dropped', async ({
  page,
}) => {
  await page.goto('/');
  await expect(page.getByTestId('state')).toHaveText('connected');
  await expect(page.getByTestId('total')).toHaveText('10000', { timeout: 15_000 });

  // Confirm the grid is live before the kill.
  const body = page.locator('.sc-grid-body');
  const beforeKill = await body.textContent();
  await expect.poll(() => body.textContent(), { timeout: 10_000 }).not.toBe(beforeKill);

  // Drop the socket and measure reconnect + resume → live data again, broken into phases. We poll the
  // grid body fast (50ms) so detection latency doesn't dominate the measurement.
  const atKill = await body.textContent();
  const start = Date.now();
  await page.evaluate(() => {
    (globalThis as { __forceReconnect?: () => void }).__forceReconnect?.();
  });
  await expect(page.getByTestId('state')).toHaveText('disconnected', { timeout: 5_000 });
  await expect(page.getByTestId('state')).toHaveText('connected', { timeout: 5_000 });
  // The gate must prove RESUME continuity, not a fresh-WELCOME re-subscribe: data-resumed is set only
  // when the server honoured resume (RESUMED), never on a fresh session (Codex review, !33).
  await expect(page.getByTestId('state')).toHaveAttribute('data-resumed', 'true', {
    timeout: 5_000,
  });
  const reconnectedMs = Date.now() - start;
  // The grid resumes live (deltas flow again after the RESUMED replay). This is a liveness check, not
  // part of the <1s gate: the wall-clock to a *visible* tick also includes the conflation cadence and
  // waiting for one of the 50 viewport rows to change, which is rendering latency, not resume latency.
  await expect.poll(() => body.textContent(), { timeout: 5_000, intervals: [50] }).not.toBe(atKill);
  const liveMs = Date.now() - start;

  // L9: the kill-and-resume handshake (socket drop → reconnect → RESUMED, session+streams restored)
  // completes well under 1s. Reaching `connected` means the session resumed and deltas are flowing.
  // eslint-disable-next-line no-console
  console.log(
    `[perf] kill→resumed(connected): ${String(reconnectedMs)}ms · kill→visible tick: ${String(liveMs)}ms (L9 gate: resume < 1000ms)`
  );
  expect(reconnectedMs).toBeLessThan(1000);
});
