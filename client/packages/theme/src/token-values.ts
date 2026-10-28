/**
 * Theme token name and value syntax (#310; theme-engine.md, "Token values"). A token value reaches
 * AntD's generated `<style>` text, ECharts' HTML `style` attributes and `:root` custom properties, so
 * its syntax is a security boundary: no accepted value contains `;`, `{`, `}`, quotes, `<`, `>`, `\`,
 * `*` (so no comment), `@`, `:` or `url(`. The server runs the same rule
 * (`ThemeTokenValues.java`); `metadata/vectors/themes/token-values-v1.json` pins both.
 *
 * Every check is a bounded scan: a value over {@link MAX_VALUE_LENGTH} characters is refused before it
 * is parsed, and the patterns have no nested quantifiers.
 */
import type { ThemeDefinition } from './tokens.js';

export type TokenKind = 'color' | 'density';

/** No built-in value exceeds 30 characters; anything this long is refused unparsed. */
export const MAX_VALUE_LENGTH = 200;

const NAME = /^--sc-[a-z0-9-]+$/;
const SEED_NAME = /^[a-z0-9-]+$/;
/** The resolver's own reference pattern, as the WHOLE value. */
const REFERENCE = /^var\(--sc-[a-z0-9-]+\)$/;
const HEX = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{6})$/;
const RGB_CALL = /^(rgba?)\(([^()]*)\)$/;
// Spelled out, not `\s`: Java's `\s` and JS's differ (JS adds Unicode spaces); both sides use these.
const ARGUMENT_SEPARATORS = /[ \t\n\r\f,/]+/;

/**
 * Whether `value` is a non-negative `px` length: `0`, or digits with an optional point followed by at
 * least one digit, then `px` (`28px`, `13.5px`; not `.5px` or `13.px`). A character scan.
 */
function isLength(value: string): boolean {
  if (value === '0') {
    return true;
  }
  if (!value.endsWith('px')) {
    return false;
  }
  const body = value.slice(0, -2);
  const point = body.indexOf('.');
  const whole = point === -1 ? body : body.slice(0, point);
  const fraction = point === -1 ? '1' : body.slice(point + 1);
  const digitsOnly = (s: string): boolean => {
    for (let i = 0; i < s.length; i++) {
      const c = s.charCodeAt(i);
      if (c < 48 || c > 57) {
        return false;
      }
    }
    return s.length > 0;
  };
  return digitsOnly(whole) && digitsOnly(fraction);
}

/**
 * Whether `part` is a plain decimal number: an optional sign, digits, at most one point with a digit
 * after it. A character scan, not a regex: no backtracking on untrusted input.
 */
function isNumber(part: string): boolean {
  let digits = 0;
  let points = 0;
  for (let i = 0; i < part.length; i++) {
    const c = part.charCodeAt(i);
    if (c >= 48 && c <= 57) {
      digits++;
    } else if (c === 46) {
      points++;
      // CSS needs a digit after the point (`3.` is not a number there, though JS reads it).
      const next = part.charCodeAt(i + 1);
      if (!(next >= 48 && next <= 57)) {
        return false;
      }
    } else if (!(i === 0 && (c === 43 || c === 45))) {
      return false;
    }
  }
  return digits > 0 && points <= 1;
}

/** Whether `name` is a framework token name (`--sc-` and lowercase letters, digits, hyphens). */
export function isTokenName(name: string): boolean {
  return NAME.test(name);
}

/**
 * A colour the theme package's own parser reads (oklch.ts `parseColorToLinearRgb`: the contrast
 * advisory and the ramp generator) and AntD and ECharts take as given: `#rgb`, `#rrggbb`, or a
 * lowercase `rgb()`/`rgba()` of three or four plain numbers (design review: a wider set crashed the
 * editor's contrast check and degraded AntD's derived palette). Widening it later is additive.
 */
function isColour(value: string): boolean {
  if (HEX.test(value)) {
    return true;
  }
  const call = RGB_CALL.exec(value);
  if (call === null) {
    return false;
  }
  const parts = (call[2] ?? '').split(ARGUMENT_SEPARATORS).filter((part) => part !== '');
  return (parts.length === 3 || parts.length === 4) && parts.every(isNumber);
}

/**
 * Whether `value` is a valid raw token value for a theme of `kind`: empty, exactly one `var(--sc-…)`
 * reference, or a literal of the kind (a colour, or a non-negative `px` length).
 */
export function isTokenValue(kind: TokenKind, value: string): boolean {
  if (value.length > MAX_VALUE_LENGTH) {
    return false;
  }
  if (value === '' || REFERENCE.test(value)) {
    return true;
  }
  return kind === 'color' ? isColour(value) : isLength(value);
}

/**
 * The first token name or value in a theme that breaks the rule, as a message naming the token (never
 * echoing the value, which may be hostile), or `undefined`. Every position the merge reads is checked:
 * a color theme's `ref.ramps`, `series`, `ref.series`, `semantic` and `component`, and its
 * `ref.seeds` (literal colours only: they feed the ramp generator, not the resolver); a density
 * theme's `tokens`.
 */
export function themeTokenError(theme: ThemeDefinition): string | undefined {
  const check = (
    kind: TokenKind,
    map: Readonly<Record<string, unknown>> | undefined,
    where: string
  ) => {
    for (const [name, value] of Object.entries(map ?? {})) {
      if (!isTokenName(name)) {
        return `${where}: a token name is not a valid --sc- name`;
      }
      if (typeof value !== 'string' || !isTokenValue(kind, value)) {
        return `${where}: invalid value for ${name}`;
      }
    }
    return undefined;
  };
  if (theme.kind === 'density') {
    return check('density', theme.tokens, 'tokens');
  }
  const tokens = theme.tokens;
  const ref = tokens.ref;
  for (const [where, series] of [
    ['series', tokens.series],
    ['ref.series', ref?.series],
  ] as const) {
    for (const [i, value] of (series ?? []).entries()) {
      if (typeof value !== 'string' || !isTokenValue('color', value)) {
        return `${where}: invalid value at index ${String(i)}`;
      }
    }
  }
  for (const [name, value] of Object.entries(ref?.seeds ?? {})) {
    if (value === '') {
      continue; // dropped like any empty value (interpreter.ts strRecord), as the server skips it
    }
    // A seed's NAME becomes part of its ramp's token names (`--sc-ref-<seed>-50`), so it obeys the
    // name rule's suffix; its value is a literal colour (the ramp generator does not resolve).
    if (!SEED_NAME.test(name)) {
      return 'ref.seeds: a seed name is not lowercase letters, digits and hyphens';
    }
    if (
      typeof value !== 'string' ||
      value === '' ||
      REFERENCE.test(value) ||
      !isTokenValue('color', value)
    ) {
      return `ref.seeds: invalid value for seed ${name}`;
    }
  }
  return (
    check('color', ref?.ramps, 'ref.ramps') ??
    check('color', tokens.semantic, 'semantic') ??
    check('color', tokens.component, 'component')
  );
}
