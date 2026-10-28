/**
 * The two direction colours of the finance panels (#295 order book, #296 depth chart, and since #309
 * the candlestick, whose up/down map to bid/ask here): each panel's own colour settings when they hold
 * a colour the panel can paint, else a paintable theme up/down token, else a fixed fallback. One copy,
 * so the panels resolve colours alike.
 */
import type { PanelContext } from '@soliscode/panel-sdk';

const FALLBACK_BID = '#1ea672';
const FALLBACK_ASK = '#dc2626';

export interface SideColors {
  readonly bid: string;
  readonly ask: string;
}

/**
 * A colour for a panel that paints with the CSSOM (the order book: `style.color = …`, which assigns one
 * property and cannot carry a declaration), or `undefined`. Without `CSS.supports` (no CSSOM), accepted.
 */
function cssColor(value: string): string | undefined {
  const ok =
    typeof CSS === 'undefined' ||
    typeof CSS.supports !== 'function' ||
    CSS.supports('color', value);
  return ok ? value : undefined;
}

let probe: CanvasRenderingContext2D | null | undefined;

/**
 * The colour a canvas makes of `value`, in the canvas's OWN serialisation (e.g. `#rrggbb`, `rgba(…)`, `oklch(…)`, `color(srgb …)`), or
 * `undefined` if a canvas cannot paint it: for a panel that draws with ECharts (the depth chart, the
 * candlestick). The value is assigned to a 2D context's `fillStyle` from two different starting
 * colours; it is a colour only if both land on the same value (an unparseable one leaves each start in
 * place, and black and white are themselves colours).
 *
 * The SERIALISED value is returned, never the input, because ECharts writes series colours into HTML:
 * its tooltip markers' `style` attribute (HTML-escaped) and, with an item trigger, the tooltip arrow
 * (not escaped). A browser's colour parser accepts comments, so a value that parses as one colour can
 * still carry `;position:fixed…` or `"><style>…` inside `/* … *\/` (measured in Chromium and WebKit,
 * #309 review); the canvas's serialisation of it is a plain `#010203`. So whatever reaches ECharts
 * holds no comment, quote, `;` or unclosed function, by construction. A canvas cannot resolve
 * `var(--x)` (which `CSS.supports` accepts), and `currentColor` serialises as black, since the probe
 * canvas is not in the page. Without a 2D context, nothing is paintable (`undefined`): ECharts'
 * canvas renderer could not draw it either.
 */
export function canvasColor(value: string): string | undefined {
  // Looked up once, a missing context included (`??=` would look it up again on every null).
  if (probe === undefined) {
    probe = document.createElement('canvas').getContext('2d') ?? null;
  }
  if (probe === null) {
    return undefined;
  }
  probe.fillStyle = '#000000';
  probe.fillStyle = value;
  const fromBlack: unknown = probe.fillStyle;
  probe.fillStyle = '#ffffff';
  probe.fillStyle = value;
  return typeof fromBlack === 'string' && probe.fillStyle === fromBlack ? fromBlack : undefined;
}

/**
 * The colours from the panel's two colour settings, else the theme's chart up/down tokens, else a
 * fallback. `paint` decides what the panel can paint and returns the value to use (`cssColor`, or
 * `canvasColor`'s serialisation): a setting OR token it refuses is skipped, so an unpaintable value
 * never reaches the DOM or the chart.
 */
export function sideColors(
  ctx: {
    readonly settings: Pick<PanelContext['settings'], 'get'>;
    readonly theme: PanelContext['theme'];
  },
  bidSetting: string,
  askSetting: string,
  paint: (value: string) => string | undefined = cssColor
): SideColors {
  const pick = (setting: string, tokens: readonly string[], fallback: string): string => {
    const set = ctx.settings.get<unknown>(setting);
    const fromSetting = typeof set === 'string' && set !== '' ? paint(set) : undefined;
    if (fromSetting !== undefined) {
      return fromSetting;
    }
    for (const name of tokens) {
      const value = ctx.theme.token(name);
      const fromToken = value !== undefined && value !== '' ? paint(value) : undefined;
      if (fromToken !== undefined) {
        return fromToken;
      }
    }
    return fallback;
  };
  return {
    bid: pick(bidSetting, ['--sc-chart-up', '--sc-up'], FALLBACK_BID),
    ask: pick(askSetting, ['--sc-chart-down', '--sc-down'], FALLBACK_ASK),
  };
}
