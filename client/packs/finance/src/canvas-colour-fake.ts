/**
 * Test support (imported only by tests): a 2D canvas context that parses colours the way a browser
 * canvas does, for the colour check (`isCanvasColor`). It keeps a hex or `rgb()` value and ignores
 * anything else (`var(--x)`, a declaration), leaving the previous `fillStyle`. The SDK kit's own jsdom
 * stub answers every read with a new function, which no colour check can use. Charts in the tests draw
 * with the SVG renderer and never reach this; `measureText` is for ECharts' text layout.
 */
const PAINTABLE = /^(#[0-9a-f]{3,8}|rgba?\([0-9., ]+\))$/i;

export function installCanvasColourFake(): void {
  Object.defineProperty(HTMLCanvasElement.prototype, 'getContext', {
    configurable: true,
    value(this: HTMLCanvasElement) {
      let fill = '#000000';
      const target: Record<string | symbol, unknown> = {
        canvas: this,
        measureText: (text: string) => ({ width: text.length * 7 }),
      };
      return new Proxy(target, {
        get: (t, prop) => (prop === 'fillStyle' ? fill : prop in t ? t[prop] : () => undefined),
        set: (_t, prop, v: unknown) => {
          if (prop === 'fillStyle' && typeof v === 'string' && PAINTABLE.test(v)) {
            fill = v.toLowerCase();
          }
          return true;
        },
      });
    },
  });
}
