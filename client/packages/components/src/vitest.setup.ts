import '@testing-library/jest-dom/vitest';
import { cleanup, configure } from '@testing-library/react';
import { afterEach, vi } from 'vitest';

// `waitFor`/`findBy*` have their OWN default timeout (1000ms) — independent of vitest's `testTimeout`.
// The antd components (CommandForm, toast notifier, notification panel) render through antd's async
// portal/message machinery, and under the full parallel coverage run (many vitest workers oversubscribing
// the CPUs) that render's tail latency exceeds 1s, so the async utils intermittently give up before the
// element appears (issue #59 — e.g. toast "expected '' to contain 'Order filled'"). Raise the async-util
// timeout so the query polls long enough; kept under the 20s `testTimeout` (vitest.config.ts) so a genuine
// stall still fails with the query's helpful message rather than a bare test timeout.
configure({ asyncUtilTimeout: 15_000 });

// Unmount the rendered tree after each test so DOM (and antd portals) don't accumulate across tests.
afterEach(() => {
  cleanup();
});

// antd reads window.matchMedia + ResizeObserver (responsive + overflow handling); jsdom provides neither.
if (typeof window.matchMedia !== 'function') {
  window.matchMedia = vi.fn().mockImplementation((query: string) => ({
    matches: false,
    media: query,
    onchange: null,
    addListener: vi.fn(),
    removeListener: vi.fn(),
    addEventListener: vi.fn(),
    removeEventListener: vi.fn(),
    dispatchEvent: vi.fn(),
  }));
}

if (typeof globalThis.ResizeObserver === 'undefined') {
  globalThis.ResizeObserver = class {
    observe(): void {}
    unobserve(): void {}
    disconnect(): void {}
  };
}
