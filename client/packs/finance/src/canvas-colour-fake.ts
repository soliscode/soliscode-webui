/**
 * Test support (imported only by tests): a 2D canvas context whose `fillStyle` parses and SERIALISES
 * colours much as a browser canvas does, for `canvasColor`: it ignores CSS comments anywhere when parsing,
 * as WebKit does (Chromium only inside function arguments), so `rgb(1,2,3/*;position:fixed*\/)` is a
 * colour, and it reads back its own serialisation (`#010203`), never the input. It accepts only hex and
 * `rgb()`, and is stricter than a browser on an unclosed function (both engines close `rgb(1,2,3`);
 * anything it does not accept (`var(--x)`, a declaration) leaves the previous `fillStyle`. The SDK kit's jsdom stub answers every read with a new function, which no
 * colour check can use. ECharts in the tests paints with the SVG renderer, but measures text through
 * this context, hence `measureText`.
 */
const HEX = /^#([0-9a-f]{3}|[0-9a-f]{6})$/i;
const RGB = /^rgb\(\s*(\d{1,3})\s*,\s*(\d{1,3})\s*,\s*(\d{1,3})\s*\)$/i;

function serialise(input: string): string | undefined {
  const value = input.replace(/\/\*[\s\S]*?\*\//g, '').trim();
  const hex = HEX.exec(value);
  if (hex) {
    const h = hex[1] ?? '';
    const full = h.length === 3 ? h.replace(/./g, (c) => c + c) : h;
    return `#${full.toLowerCase()}`;
  }
  const rgb = RGB.exec(value);
  if (rgb) {
    const parts = rgb.slice(1, 4).map(Number);
    if (parts.every((n) => n <= 255)) {
      return `#${parts.map((n) => n.toString(16).padStart(2, '0')).join('')}`;
    }
  }
  return undefined;
}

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
          const parsed = prop === 'fillStyle' && typeof v === 'string' ? serialise(v) : undefined;
          if (parsed !== undefined) {
            fill = parsed;
          }
          return true;
        },
      });
    },
  });
}
