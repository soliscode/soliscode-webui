// Registers @testing-library/jest-dom matchers (toBeInTheDocument, toHaveTextContent, …) for the
// React component tests, and cleans up the DOM between tests.
import '@testing-library/jest-dom/vitest';
import { cleanup } from '@testing-library/react';
import { afterEach } from 'vitest';

// Dockview (dockview-core) measures its container via ResizeObserver, which jsdom does not implement.
// jsdom also reports zero element geometry, so the dock tree never lays out meaningfully here — real
// layout/drag/dock behavior is covered by Playwright. This no-op shim only lets the React wrapper
// mount without throwing so we can smoke-test the wiring.
class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}
// The DOM lib types declare ResizeObserver as always present; view globalThis as optional so the
// runtime guard (jsdom genuinely lacks it) is honest rather than a "this is never undefined" lint error.
const g = globalThis as { ResizeObserver?: typeof ResizeObserver };
g.ResizeObserver ??= ResizeObserverStub as unknown as typeof ResizeObserver;

afterEach(() => {
  cleanup();
});
