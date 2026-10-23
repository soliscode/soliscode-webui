// The DOM a pack's kit tests run in (ADR-0045 §S6, #276), loaded by panelPackTest(). jsdom has no layout
// and no paint: it lacks ResizeObserver, matchMedia (antd reads it) and a 2D canvas (ECharts' canvas
// renderer paints to one). These stubs let a pack's SHIPPED code run its calls through; nothing here
// draws, so what a panel looks like is a browser test's job, never the kit's. Each is installed only
// when the environment lacks it, so a real implementation (the `canvas` package, a browser) wins.
class ResizeObserverStub {
  observe() {}
  unobserve() {}
  disconnect() {}
}
globalThis.ResizeObserver ??= ResizeObserverStub;

if (typeof window !== 'undefined' && typeof window.matchMedia !== 'function') {
  window.matchMedia = (query) => ({
    matches: false,
    media: query,
    onchange: null,
    addListener() {},
    removeListener() {},
    addEventListener() {},
    removeEventListener() {},
    dispatchEvent: () => false,
  });
}

if (typeof HTMLCanvasElement !== 'undefined') {
  // Probed, not assumed: jsdom answers null (and logs "not implemented") unless `canvas` is installed.
  const probe = HTMLCanvasElement.prototype.getContext;
  let real = false;
  const original = console.error;
  console.error = () => undefined;
  try {
    real = probe.call(document.createElement('canvas'), '2d') !== null;
  } catch {
    real = false;
  } finally {
    console.error = original;
  }
  if (!real) {
    HTMLCanvasElement.prototype.getContext = function getContext() {
      return new Proxy(
        { canvas: this, measureText: (text) => ({ width: String(text).length * 7 }) },
        {
          get: (target, prop) => (prop in target ? target[prop] : () => undefined),
          set: () => true,
        }
      );
    };
  }
}
