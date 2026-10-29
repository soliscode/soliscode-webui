/**
 * Whether a send's params match its intent's declaration (ADR-0048 D3 step 2), the ONE rule the shell's
 * `send` and the kit's fake both apply: exactly the declared keys, each of its declared type. A pack bug
 * is refused here, before any application expression sees the values.
 */
import type { IntentValue } from './contract.js';
import type { IntentParamDeclaration } from './declaration.js';

/** The longest decimal string an intent param takes, as the ladder's own exact reader. */
export const MAX_DECIMAL_LENGTH = 64;

/** Undefined when `params` match `declared` exactly; else a one-line reason naming the param. */
export function intentParamsProblem(
  declared: readonly IntentParamDeclaration[],
  params: Readonly<Record<string, IntentValue>>
): string | undefined {
  const raw: unknown = params; // the declared type is what a pack SHOULD pass; this is what it did
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) {
    return 'params must be an object';
  }
  const names = new Set(declared.map((p) => p.id));
  for (const key of Object.keys(params)) {
    if (!names.has(key)) {
      return `'${key}' is not a param of this intent`;
    }
  }
  for (const param of declared) {
    if (!Object.hasOwn(params, param.id)) {
      return `'${param.id}' is missing`;
    }
    const value: unknown = params[param.id];
    if (!matches(param.type, value)) {
      return `'${param.id}' must be ${describe(param.type)}`;
    }
  }
  return undefined;
}

function matches(type: IntentParamDeclaration['type'], value: unknown): boolean {
  switch (type) {
    case 'string':
      return typeof value === 'string';
    case 'decimal':
      return (
        typeof value === 'string' && value.length <= MAX_DECIMAL_LENGTH && isPlainDecimal(value)
      );
    case 'integer':
      return typeof value === 'number' && Number.isSafeInteger(value);
    case 'boolean':
      return typeof value === 'boolean';
  }
}

function describe(type: IntentParamDeclaration['type']): string {
  switch (type) {
    case 'string':
      return 'a string';
    case 'decimal':
      return `a plain decimal string of at most ${String(MAX_DECIMAL_LENGTH)} characters`;
    case 'integer':
      return 'a safe integer';
    case 'boolean':
      return 'a boolean';
  }
}

/**
 * A plain decimal: an optional leading minus, digits, and an optional `.` followed by digits; never an
 * exponent, a sign `+`, whitespace, or a bare `.5` / `1.`. Scanned, not matched, so no regex backtracks.
 */
function isPlainDecimal(text: string): boolean {
  let i = text.startsWith('-') ? 1 : 0;
  const digits = (): number => {
    const start = i;
    while (i < text.length && text.charCodeAt(i) >= 48 && text.charCodeAt(i) <= 57) {
      i += 1;
    }
    return i - start;
  };
  if (digits() === 0) {
    return false;
  }
  if (i === text.length) {
    return true;
  }
  if (text[i] !== '.') {
    return false;
  }
  i += 1;
  return digits() > 0 && i === text.length;
}
