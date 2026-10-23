/**
 * A declared value rule (an option or a setting: `type`, `values`, `minimum`, `maximum`) as JSON Schema,
 * deciding what `valueMatchesDeclaration` (TS) and `SettingValues.matches` (Java) decide: the two are one
 * rule, pinned by `metadata/vectors/setting-values` (#271), which `values.test.ts` also runs against this.
 *
 * Never stricter than that rule. Looser in two stated places:
 *   - a `decimal` may be a numeric STRING, which JSON Schema can neither parse as JavaScript does nor
 *     bound by value, so any string is accepted;
 *   - an `integer` is a `number` here: publish accepts `5.0` (a shared vector pins it), but VS Code's JSON
 *     service decides `integer` from the literal TEXT (no `.`), so `"type": "integer"` would underline it.
 *     (`multipleOf: 1` is no answer: ajv checks it with parseInt, which refuses values of 1e21 and up.)
 */
import { asValueRule } from '@soliscode/panel-sdk';

/** A JSON Schema node (only the keywords this package emits). */
export type Schema = boolean | { readonly [keyword: string]: unknown };

/** Bounds only when they are finite numbers: a bound the rule ignores must not constrain here either. */
function bounds(rule: ReturnType<typeof asValueRule>): Record<string, number> {
  return {
    ...(rule.minimum !== undefined ? { minimum: rule.minimum } : {}),
    ...(rule.maximum !== undefined ? { maximum: rule.maximum } : {}),
  };
}

/**
 * The schema for one value of `declaration`, or `true` (anything) for a type the rule does not cover:
 * the server checks nothing it does not cover, so neither may this.
 */
export function valueSchema(declaration: unknown): Schema {
  const rule = asValueRule(
    typeof declaration === 'object' && declaration !== null
      ? (declaration as Record<string, unknown>)
      : {}
  );
  switch (rule.type) {
    case 'boolean':
      return { type: 'boolean' };
    case 'string':
    case 'color':
      return { type: 'string' };
    case 'enum': {
      // Strict equality in the rule: an object or array entry never matches, so it is no member here.
      const members = (rule.values ?? []).filter(
        (v) => v === null || ['string', 'number', 'boolean'].includes(typeof v)
      );
      return members.length === 0 ? false : { enum: members };
    }
    case 'integer':
    case 'number':
    case 'duration':
      return { type: 'number', ...bounds(rule) };
    case 'decimal':
      return { anyOf: [{ type: 'number', ...bounds(rule) }, { type: 'string' }] };
    case 'action':
      return false; // an action has no value (ADR-0023)
    default:
      return true;
  }
}

/** The types `valueSchema` checks: the server's `SettingValues.COVERED_TYPES`. */
export const COVERED_TYPES: readonly string[] = [
  'boolean',
  'string',
  'color',
  'enum',
  'integer',
  'number',
  'duration',
  'decimal',
];
