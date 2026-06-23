/**
 * Perceptual colour maths for user-theme authoring (ADR-0017; theme-engine.md §"Seed → ramp
 * generation"). Implemented IN-HOUSE — no `culori`/`chroma.js` dependency: the ADR/engine spec name
 * those only as example libraries, and the actual decision is "generate concrete values at author/save
 * time", which a small OKLCH↔sRGB converter satisfies while avoiding the pnpm supply-chain age gate and
 * a license-check addition. Built-in themes ship hand-tuned concrete ramps, so generation is used only
 * for user themes (best-effort; the contrast check is a non-blocking warning).
 *
 * OKLCH↔sRGB uses Björn Ottosson's OKLab matrices. {@link oklchToHex} gamut-maps by reducing chroma
 * until the colour fits sRGB (saturated seeds at light/dark steps would otherwise clip).
 */

/** An OKLCH colour: lightness 0..1, chroma ≥ 0, hue in radians. */
export interface Oklch {
  l: number;
  c: number;
  h: number;
}

function clamp01(x: number): number {
  return x < 0 ? 0 : x > 1 ? 1 : x;
}

function srgbToLinear(c: number): number {
  return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
}

function linearToSrgb(c: number): number {
  return c <= 0.0031308 ? 12.92 * c : 1.055 * Math.pow(c, 1 / 2.4) - 0.055;
}

/**
 * Parse a CSS colour to linear-light RGB (0..1 each): `#rgb`/`#rrggbb` or `rgb()`/`rgba()`. Alpha is
 * ignored (the contrast lint treats colours as opaque — semantic anchors like `rgba(0,0,0,.88)` text
 * read as their solid colour, which is the right call for a non-blocking AA advisory). A malformed
 * hex throws; a malformed `rgb()/rgba()` reads its unparsable channels as 0 (best-effort, since this
 * only feeds the non-blocking contrast advisory).
 */
function parseColorToLinearRgb(input: string): [number, number, number] {
  const s = input.trim();
  if (s.startsWith('rgb')) {
    const parts = s
      .replace(/^rgba?\(/, '')
      .replace(/\)$/, '')
      .split(/[,/\s]+/)
      .filter((p) => p !== '');
    const channel = (i: number): number => srgbToLinear(clamp01((Number(parts[i]) || 0) / 255));
    return [channel(0), channel(1), channel(2)];
  }
  let h = s.replace(/^#/, '');
  if (h.length === 3) {
    h = h
      .split('')
      .map((ch) => ch + ch)
      .join('');
  }
  if (!/^[0-9a-fA-F]{6}$/.test(h)) {
    throw new Error(`invalid colour: ${input}`);
  }
  const r = parseInt(h.slice(0, 2), 16) / 255;
  const g = parseInt(h.slice(2, 4), 16) / 255;
  const b = parseInt(h.slice(4, 6), 16) / 255;
  return [srgbToLinear(r), srgbToLinear(g), srgbToLinear(b)];
}

/** Convert a hex colour to OKLCH. */
export function hexToOklch(hex: string): Oklch {
  const [r, g, b] = parseColorToLinearRgb(hex);
  const l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b;
  const m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b;
  const s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b;
  const l_ = Math.cbrt(l);
  const m_ = Math.cbrt(m);
  const s_ = Math.cbrt(s);
  const okL = 0.2104542553 * l_ + 0.793617785 * m_ - 0.0040720468 * s_;
  const okA = 1.9779984951 * l_ - 2.428592205 * m_ + 0.4505937099 * s_;
  const okB = 0.0259040371 * l_ + 0.7827717662 * m_ - 0.808675766 * s_;
  return { l: okL, c: Math.hypot(okA, okB), h: Math.atan2(okB, okA) };
}

/** OKLCH → linear-light RGB (may fall outside [0,1] when out of gamut). */
function oklchToLinearRgb({ l, c, h }: Oklch): [number, number, number] {
  const a = c * Math.cos(h);
  const b = c * Math.sin(h);
  const l_ = l + 0.3963377774 * a + 0.2158037573 * b;
  const m_ = l - 0.1055613458 * a - 0.0638541728 * b;
  const s_ = l - 0.0894841775 * a - 1.291485548 * b;
  const lc = l_ * l_ * l_;
  const mc = m_ * m_ * m_;
  const sc = s_ * s_ * s_;
  return [
    4.0767416621 * lc - 3.3077115913 * mc + 0.2309699292 * sc,
    -1.2684380046 * lc + 2.6097574011 * mc - 0.3413193965 * sc,
    -0.0041960863 * lc - 0.7034186147 * mc + 1.707614701 * sc,
  ];
}

function inGamut(rgb: [number, number, number]): boolean {
  return rgb.every((c) => c >= -0.0001 && c <= 1.0001);
}

function toHexChannel(linear: number): string {
  const v = Math.round(clamp01(linearToSrgb(clamp01(linear))) * 255);
  return v.toString(16).padStart(2, '0');
}

/**
 * Convert OKLCH to a `#rrggbb` hex, gamut-mapping by reducing chroma toward grey until the colour fits
 * sRGB (preserves lightness + hue, which matters far more than chroma for a tonal ramp). A final clamp
 * absorbs tiny floating-point overshoots.
 */
export function oklchToHex(color: Oklch): string {
  let { c } = color;
  let rgb = oklchToLinearRgb({ ...color, c });
  // Binary search the largest in-gamut chroma ≤ the requested one.
  if (!inGamut(rgb)) {
    let lo = 0;
    let hi = c;
    for (let i = 0; i < 20; i++) {
      c = (lo + hi) / 2;
      rgb = oklchToLinearRgb({ ...color, c });
      if (inGamut(rgb)) {
        lo = c;
      } else {
        hi = c;
      }
    }
    rgb = oklchToLinearRgb({ ...color, c: lo });
  }
  return `#${toHexChannel(rgb[0])}${toHexChannel(rgb[1])}${toHexChannel(rgb[2])}`;
}

/** Tonal-ramp steps: label → target OKLCH lightness (perceptually-spaced, light→dark). */
const RAMP_STEPS: ReadonlyArray<readonly [string, number]> = [
  ['50', 0.97],
  ['100', 0.93],
  ['200', 0.86],
  ['300', 0.77],
  ['400', 0.68],
  ['500', 0.6],
  ['600', 0.52],
  ['700', 0.44],
  ['800', 0.35],
  ['900', 0.26],
  ['950', 0.18],
];

/**
 * Expand a seed colour into a tonal ramp (theme-engine.md): keeps the seed's hue, varies lightness per
 * step over a perceptual scale, and tapers chroma toward the light/dark extremes (where high chroma
 * looks garish and is hard to keep in gamut); {@link oklchToHex} gamut-maps the rest. Returns a map of
 * step label (`"50"`..`"950"`) → `#rrggbb`. Deterministic and dependency-free.
 */
export function generateRamp(seedHex: string): Record<string, string> {
  const seed = hexToOklch(seedHex);
  const out: Record<string, string> = {};
  for (const [label, lightness] of RAMP_STEPS) {
    // Chroma peaks near the mid-ramp and eases off at the ends (distance from L≈0.6).
    const taper = Math.max(0.2, 1 - Math.abs(lightness - 0.6) * 1.1);
    out[label] = oklchToHex({ l: lightness, c: seed.c * taper, h: seed.h });
  }
  return out;
}

/** WCAG relative luminance of a CSS colour (`#hex`/`rgb()`/`rgba()`; 0 = black, 1 = white). */
export function relativeLuminance(color: string): number {
  const [r, g, b] = parseColorToLinearRgb(color);
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

/** WCAG 2.1 contrast ratio between two CSS colours (`#hex`/`rgb()`/`rgba()`; 1..21). */
export function contrastRatio(a: string, b: string): number {
  const la = relativeLuminance(a);
  const lb = relativeLuminance(b);
  const lighter = Math.max(la, lb);
  const darker = Math.min(la, lb);
  return (lighter + 0.05) / (darker + 0.05);
}
