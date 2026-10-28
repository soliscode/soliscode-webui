/**
 * Exact decimal arithmetic for the ladder (#298): a value is a scaled BigInt, `units / 10^scale`. Only
 * plain decimals of at most {@link MAX_PRICE_LENGTH} characters are read (BigInt parsing grows faster
 * than linear, so a longer string is never parsed; the order book's bound), and a float64 is read
 * through its shortest decimal form (`String(n)`), refused if that has an exponent.
 */
import type { SlotValue } from '@soliscode/panel-sdk';

import { isPlainDecimal } from './decimal.js';
import { MAX_PRICE_LENGTH } from './order-book-model.js';

export interface Exact {
  readonly units: bigint;
  readonly scale: number;
}

/** A value as an exact decimal, or `undefined` if it is not one (non-plain, too long, non-finite). */
export function exact(value: SlotValue | undefined): Exact | undefined {
  const text =
    typeof value === 'string'
      ? value
      : typeof value === 'number' && Number.isFinite(value)
        ? String(value)
        : undefined;
  if (text === undefined || text.length > MAX_PRICE_LENGTH || !isPlainDecimal(text)) {
    return undefined;
  }
  const negative = text.startsWith('-');
  const body = negative ? text.slice(1) : text;
  const dot = body.indexOf('.');
  const scale = dot < 0 ? 0 : body.length - dot - 1;
  const units = BigInt(dot < 0 ? body : body.slice(0, dot) + body.slice(dot + 1));
  return { units: negative ? -units : units, scale };
}

/** `value` at a larger scale (never smaller: no rounding). */
function rescale(value: Exact, scale: number): bigint {
  return value.units * 10n ** BigInt(scale - value.scale);
}

/** The two values at their common (larger) scale. */
export function align(a: Exact, b: Exact): [bigint, bigint, number] {
  const scale = Math.max(a.scale, b.scale);
  return [rescale(a, scale), rescale(b, scale), scale];
}

export function compare(a: Exact, b: Exact): -1 | 0 | 1 {
  const [x, y] = align(a, b);
  return x < y ? -1 : x > y ? 1 : 0;
}

export function add(a: Exact, b: Exact): Exact {
  const [x, y, scale] = align(a, b);
  return { units: x + y, scale };
}

export function subtract(a: Exact, b: Exact): Exact {
  const [x, y, scale] = align(a, b);
  return { units: x - y, scale };
}

/** `a + n × step` for an integer `n`. */
export function step(a: Exact, n: number, by: Exact): Exact {
  const [x, y, scale] = align(a, by);
  return { units: x + BigInt(n) * y, scale };
}

/** Floor division of integers (BigInt `/` truncates toward zero; this rounds toward −∞). */
function floorDiv(x: bigint, y: bigint): bigint {
  const q = x / y;
  return x % y !== 0n && x < 0n !== y < 0n ? q - 1n : q;
}

/**
 * The grid row of `p`, EXACTLY: `origin + floor((p − origin) / tick) × tick`, floored toward −∞, at
 * the grid's scale (the larger of the origin's and the tick's). All in BigInt: a tick COUNT through a
 * `Number` would round beyond 2^53 ticks (review of !489: a 0.00000001 tick over prices from
 * 90,071,992.55 landed sizes on a neighbour). `tick` must be positive.
 */
export function floorOnGrid(p: Exact, tick: Exact, origin: Exact): Exact {
  const scale = Math.max(p.scale, tick.scale, origin.scale);
  const at = (x: Exact): bigint => x.units * 10n ** BigInt(scale - x.scale);
  const o = at(origin);
  const t = at(tick);
  const units = o + floorDiv(at(p) - o, t) * t;
  const gridScale = Math.max(origin.scale, tick.scale);
  // Exact: origin and tick, hence every grid price, are multiples of 10^(scale − gridScale) units.
  return { units: units / 10n ** BigInt(scale - gridScale), scale: gridScale };
}

/** How many ticks `a` is above `b` (both on the tick grid; the floor otherwise). */
export function ticksBetween(a: Exact, b: Exact, tick: Exact): number {
  const [x, y] = align(a, b);
  const [d, t] = align({ units: x - y, scale: Math.max(a.scale, b.scale) }, tick);
  return Number(floorDiv(d, t));
}

/** The exact decimal as plain text at its scale (`100.10`, `-0.05`, `7`). */
export function toText(value: Exact): string {
  const negative = value.units < 0n;
  const digits = (negative ? -value.units : value.units).toString().padStart(value.scale + 1, '0');
  const text =
    value.scale === 0
      ? digits
      : `${digits.slice(0, digits.length - value.scale)}.${digits.slice(-value.scale)}`;
  return negative ? `-${text}` : text;
}

/** A canonical key for a grid price (scale-independent: `100.10` and `100.1` share one). */
export function key(value: Exact): string {
  let { units, scale } = value;
  while (scale > 0 && units % 10n === 0n) {
    units /= 10n;
    scale -= 1;
  }
  return `${units.toString()}e-${String(scale)}`;
}
