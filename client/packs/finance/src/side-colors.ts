/**
 * The bid and ask colours of the finance book panels (#295 order book, #296 depth chart): each panel's
 * own colour settings when they hold a colour the panel can paint, else the theme's chart up/down tokens, else a fixed
 * fallback. One copy, so the panels resolve colours alike.
 */
import type { PanelContext } from '@soliscode/panel-sdk';

const FALLBACK_BID = '#1ea672';
const FALLBACK_ASK = '#dc2626';

export interface SideColors {
  readonly bid: string;
  readonly ask: string;
}

/**
 * Whether a string is a CSS colour, for a panel that paints with CSS (the order book). Without
 * `CSS.supports` (no CSSOM), it is accepted.
 */
function isCssColor(value: string): boolean {
  return typeof CSS === 'undefined' || typeof CSS.supports !== 'function'
    ? true
    : CSS.supports('color', value);
}

let probe: CanvasRenderingContext2D | null | undefined;

/**
 * Whether a canvas can paint this colour, for a panel that draws with ECharts (the depth chart, the
 * candlestick). A canvas cannot resolve what CSS can (a custom-property reference such as `var(--x)`), so `CSS.supports` is not enough here: the value is assigned to a
 * 2D context's `fillStyle` from two different starting colours, and is a colour only if both
 * assignments land on the same value (an unparseable one leaves each start in place). A paintable colour
 * holds no `;`, so it cannot carry an injected declaration into ECharts' HTML tooltip markers, which
 * write series colours into a `style` attribute (#309). Without a canvas context, it falls back to the
 * CSS check.
 */
export function isCanvasColor(value: string): boolean {
  // Looked up once, a missing context included (`??=` would look it up again on every null).
  if (probe === undefined) {
    probe = document.createElement('canvas').getContext('2d') ?? null;
  }
  if (probe === null) {
    return isCssColor(value);
  }
  probe.fillStyle = '#000000';
  probe.fillStyle = value;
  const fromBlack = probe.fillStyle;
  probe.fillStyle = '#ffffff';
  probe.fillStyle = value;
  return probe.fillStyle === fromBlack;
}

/**
 * The colours from the panel's two colour settings, else the theme's chart up/down tokens, else a
 * fallback. `usable` decides what the panel can paint: a setting OR token that fails it is skipped, so
 * an unpaintable value never reaches the DOM or the chart (a canvas cannot resolve `var(--x)`, which
 * `CSS.supports` accepts).
 */
export function sideColors(
  ctx: {
    readonly settings: Pick<PanelContext['settings'], 'get'>;
    readonly theme: PanelContext['theme'];
  },
  bidSetting: string,
  askSetting: string,
  usable: (value: string) => boolean = isCssColor
): SideColors {
  const pick = (setting: string, tokens: readonly string[], fallback: string): string => {
    const set = ctx.settings.get<unknown>(setting);
    if (typeof set === 'string' && set !== '' && usable(set)) {
      return set;
    }
    for (const name of tokens) {
      const value = ctx.theme.token(name);
      if (value !== undefined && value !== '' && usable(value)) {
        return value;
      }
    }
    return fallback;
  };
  return {
    bid: pick(bidSetting, ['--sc-chart-up', '--sc-up'], FALLBACK_BID),
    ask: pick(askSetting, ['--sc-chart-down', '--sc-down'], FALLBACK_ASK),
  };
}
