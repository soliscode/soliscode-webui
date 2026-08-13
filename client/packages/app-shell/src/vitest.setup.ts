// Registers @testing-library/jest-dom matchers for the React component tests, cleans up the DOM
// between tests, and shims ResizeObserver (jsdom lacks it; Dockview measures its container with it,
// so the shell's LayoutHost would otherwise throw on mount). Live layout is covered by Playwright.
import '@testing-library/jest-dom/vitest';
import { cleanup } from '@testing-library/react';
import { afterEach, vi } from 'vitest';

class ResizeObserverStub {
  observe(): void {}
  unobserve(): void {}
  disconnect(): void {}
}
const g = globalThis as { ResizeObserver?: typeof ResizeObserver };
g.ResizeObserver ??= ResizeObserverStub as unknown as typeof ResizeObserver;

// antd (the form panel's CommandForm) reads window.matchMedia, which jsdom lacks.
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

// ECharts paints to a 2D canvas context, which jsdom does not implement — a chart panel in a shell
// test would otherwise throw out of zrender's painter. This stub only has to let the render CALL
// through: real rendering and every geometry claim (#132's dial label bounds) are asserted by the
// Playwright e2e against a real browser, never here (charts.md §Testing notes).
// Guarded like the shims above by PROBING for a real 2D context: jsdom returns null unless the
// optional `canvas` package is installed, and if it ever is, that real implementation must win —
// a future test wanting true text measurement must never be silently stubbed out.
const canDrawFor2d =
  typeof HTMLCanvasElement !== 'undefined' &&
  document.createElement('canvas').getContext('2d') !== null;
if (typeof HTMLCanvasElement !== 'undefined' && !canDrawFor2d) {
  HTMLCanvasElement.prototype.getContext = (() =>
    new Proxy(
      { measureText: (text: string) => ({ width: text.length * 7 }), canvas: {} },
      {
        get: (target: Record<string, unknown>, prop: string) =>
          prop in target ? target[prop] : (): void => undefined,
        set: () => true,
      }
    )) as unknown as HTMLCanvasElement['getContext'];
}

afterEach(() => {
  cleanup();
});
