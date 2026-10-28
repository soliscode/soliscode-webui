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
const HEX = /^#(?:[0-9a-fA-F]{3}|[0-9a-fA-F]{4}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$/;
const KEYWORD = /^[A-Za-z]+$/;
const FUNCTIONS = new Set(['rgb', 'rgba', 'hsl', 'hsla', 'hwb', 'lab', 'lch', 'oklab', 'oklch']);
const SPACES = new Set([
  'srgb',
  'srgb-linear',
  'display-p3',
  'a98-rgb',
  'prophoto-rgb',
  'rec2020',
  'xyz',
  'xyz-d50',
  'xyz-d65',
]);
// `[^()]` is belt-and-braces: ARGUMENT alone refuses a parenthesis (so a mutation to `.*` is equivalent).
const FUNCTION_CALL = /^([A-Za-z]+)\(([^()]*)\)$/;
/** One argument: a number with an optional percent or angle unit, or `none`. */
const ARGUMENT =
  /^(?:none|[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?(?:%|deg|rad|grad|turn)?)$/i;
// Spelled out, not `\s`: Java's `\s` and JS's differ (JS adds Unicode spaces); both sides use these.
const ARGUMENT_SEPARATORS = /[ \t\n\r\f,/]+/;
const LENGTH = /^(?:0|\d+(?:\.\d+)?px)$/;

/** Whether `name` is a framework token name (`--sc-` and lowercase letters, digits, hyphens). */
export function isTokenName(name: string): boolean {
  return NAME.test(name);
}

function isArgumentList(args: string, firstIsSpace: boolean): boolean {
  const parts = args.split(ARGUMENT_SEPARATORS).filter((part) => part !== '');
  if (parts.length === 0) {
    return false;
  }
  return parts.every((part, i) =>
    i === 0 && firstIsSpace ? SPACES.has(part.toLowerCase()) : ARGUMENT.test(part)
  );
}

function isColour(value: string): boolean {
  if (HEX.test(value) || KEYWORD.test(value)) {
    return true;
  }
  const call = FUNCTION_CALL.exec(value);
  if (call === null) {
    return false;
  }
  const name = (call[1] ?? '').toLowerCase();
  const args = call[2] ?? '';
  if (name === 'color') {
    return isArgumentList(args, true);
  }
  return FUNCTIONS.has(name) && isArgumentList(args, false);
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
  return kind === 'color' ? isColour(value) : LENGTH.test(value);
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
