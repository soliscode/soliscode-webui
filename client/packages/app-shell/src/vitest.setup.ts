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

// The pack index (#275): every AppShell mount fetches /packs/index.json once per window. Under jsdom
// there is no server, so answer it as a deployment without a /packs route would (404): the registry
// settles "unavailable" at once, core panels render as always, and no test makes a real request.
// A test that needs an index builds its own registry and calls applyIndex.
const realFetch = globalThis.fetch;
globalThis.fetch = (input: RequestInfo | URL, init?: RequestInit) => {
  const url = typeof input === 'string' ? input : input instanceof URL ? input.href : input.url;
  return url.endsWith('/packs/index.json')
    ? Promise.resolve(new Response('', { status: 404 }))
    : realFetch(input, init);
};

// Node 25 and later define their own `localStorage` (undefined unless Node is given a file for it), and
// Vitest does not replace a global Node already has, so the tests would see Node's and not jsdom's.
// Vitest's jsdom environment exposes the DOM it made as `jsdom`.
const { jsdom } = globalThis as unknown as { jsdom: { window: Window } };
for (const name of ['localStorage', 'sessionStorage'] as const) {
  Object.defineProperty(globalThis, name, { configurable: true, value: jsdom.window[name] });
}
