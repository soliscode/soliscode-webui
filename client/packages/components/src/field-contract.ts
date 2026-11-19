import type { CommandValue } from '@soliscode/connection';

/**
 * A command parameter's carrier type (doc 07 §commands; mirrors the server's compiled
 * {@code FieldType}). {@code enum} carries as a string constrained to {@link ParamDeclaration.values}.
 */
export type ParamType =
  | 'string'
  | 'enum'
  | 'int64'
  | 'float64'
  | 'decimal'
  | 'bool'
  | 'timestamp'
  // A homogeneous, one-dimensional list of {@link ParamDeclaration.items}-typed scalars (#67). The wire
  // carrier is `ListValue`; `bulk:"array"` binds a selection into one.
  | 'list';

/** One command parameter declaration from the Application Definition (the only source of client rules). */
export interface ParamDeclaration {
  id: string;
  type: ParamType;
  required?: boolean;
  /**
   * The element scalar type for a `list` param (#67) — required for `list`, one of the seven scalar types
   * (never `list`; no nested lists). A list's other rules (`values` for enum elements, `minimum`/`maximum`
   * for numeric elements) apply PER ELEMENT via the compiled item contract.
   */
  items?: ParamType;
  /** Allowed values for an {@code enum} param (or the elements of a `list` of enums). */
  values?: string[];
  /** Inclusive numeric bound. A string preserves precision for int64/decimal beyond IEEE-754. */
  minimum?: number | string;
  maximum?: number | string;
}

/**
 * The compiled client-side contract for one parameter: validation that mirrors the server's rules
 * (forms.md T4 — derived only from the declaration, so client and server can't drift within a metadata
 * version; the server stays authoritative) and {@link toWire} which converts a form value to the exact
 * typed {@link CommandValue} (int64/timestamp → bigint, decimal → string — never IEEE float). int64 and
 * decimal bounds are compared exactly (bigint / decimal-string), matching the server's {@code BigDecimal}.
 */
export interface FieldContract {
  readonly id: string;
  readonly type: ParamType;
  readonly required: boolean;
  /** Returns an error message, or undefined when the value passes. */
  validate(value: unknown): string | undefined;
  /** Convert a value to its wire carrier; returns undefined for an absent (omitted) value. */
  toWire(value: unknown): CommandValue | undefined;
}

/**
 * The inverse of {@link FieldContract.toWire}: a wire {@link CommandValue} as a value a form control
 * can be PREFILLED with (ADR-0029 §9 — server-supplied defaults).
 *
 * It lives beside `toWire` on purpose. A second converter written wherever the prefill happened would
 * be a second set of carrier arms to keep in step, and this repo has paid for that once already
 * (ACTION_PARAMS defaults were briefly decoded by the row-cell decoder, which narrows int64 and
 * flattens a list).
 *
 * `int64` arrives as `bigint`: narrowed to a number only when that is exact, else kept as a decimal
 * STRING. Silently rounding an order id to prefill it more prettily is the one outcome worth ruling
 * out. `bytes` prefills nothing — there is no control that could show it.
 *
 * `timestamp` is the asymmetric one. The WIRE carries micros and the form works in epoch MILLIS —
 * {@link FieldContract.toWire} multiplies by 1000 on the way out — so this must divide on the way in.
 * Treating it like `int64` (which it shares a carrier with) prefills a date a thousand times too far
 * in the future and submits it, which is why the two cases are written apart rather than folded.
 */
export function fromCommandValue(value: CommandValue): unknown {
  switch (value.t) {
    case 'string':
    case 'enum':
    case 'decimal':
      return value.v;
    case 'bool':
    case 'float64':
      return value.v;
    case 'int64':
      return isSafeBigInt(value.v) ? Number(value.v) : value.v.toString();
    case 'timestamp': {
      const millis = value.v / 1000n; // micros → millis, the unit every form control speaks
      return isSafeBigInt(millis) ? Number(millis) : millis.toString();
    }
    case 'list':
      return value.v.map(fromCommandValue);
    case 'bytes':
      return undefined;
    default:
      return undefined;
  }
}

function isSafeBigInt(value: bigint): boolean {
  return value >= BigInt(Number.MIN_SAFE_INTEGER) && value <= BigInt(Number.MAX_SAFE_INTEGER);
}

const INT64_MIN = -9223372036854775808n;
const INT64_MAX = 9223372036854775807n;
const INT_RE = /^-?\d+$/;
// Not ReDoS-able, despite what `safe-regex` reports: it flags the star height 2 (`\d+` nested in
// `(...)?`) without checking for ambiguity, and there is none here — `\d` and `\.` are disjoint, so
// no input has two ways to match a prefix. Backtracking is linear: `\d+` gives back one digit per
// step and `\.` fails in O(1) against a digit. Measured on '9'.repeat(n) + 'x' (the input that
// maximises backtracking): 100k -> 0.7ms, 1M -> 5.8ms.
// eslint-disable-next-line security/detect-unsafe-regex
const DECIMAL_RE = /^-?\d+(\.\d+)?$/;
/** The smallest positive normal double (`2^-1022`); below it a double is subnormal. */
const MIN_NORMAL = 2.2250738585072014e-308;

/** Absence = null/undefined only — an empty string is a present value (matches the server, which treats
 * only null as absent). */
function isAbsent(value: unknown): boolean {
  return value === null || value === undefined;
}

/** Parse an int64 form value (string, or a safe-integer number) to a bigint, or undefined if not one. */
function parseInt64(value: unknown): bigint | undefined {
  if (typeof value === 'bigint') {
    return value;
  }
  if (typeof value === 'number') {
    return Number.isSafeInteger(value) ? BigInt(value) : undefined; // unsafe numbers already lost precision
  }
  if (typeof value === 'string' && INT_RE.test(value.trim())) {
    return BigInt(value.trim());
  }
  return undefined;
}

/**
 * A decimal string's magnitude is zero (`0`, `000`, `0.00`): its sign then means nothing (#320). Only zeros
 * and points, with a zero among them; the input is already a decimal (DECIMAL_RE, or a bound publish
 * checked), so this need not re-check the shape, and a single character class keeps it linear.
 */
function isZeroMagnitude(text: string): boolean {
  return /^[0.]+$/.test(text) && text.includes('0');
}

/**
 * Compare two decimal strings exactly (sign + integer magnitude + zero-padded fraction). A zero is
 * unsigned, as the server's `BigDecimal.compareTo` treats it: `"-0"` equals `"0"` (#320).
 */
export function compareDecimal(a: string, b: string): number {
  const negA = a.startsWith('-') && !isZeroMagnitude(a.slice(1));
  const negB = b.startsWith('-') && !isZeroMagnitude(b.slice(1));
  if (negA !== negB) {
    return negA ? -1 : 1;
  }
  const magnitude = compareMagnitude(a.replace(/^-/, ''), b.replace(/^-/, ''));
  return negA ? -magnitude : magnitude;
}

function compareMagnitude(a: string, b: string): number {
  const [aInt, aFrac = ''] = a.split('.');
  const [bInt, bFrac = ''] = b.split('.');
  const ai = (aInt ?? '').replace(/^0+(?=\d)/, '');
  const bi = (bInt ?? '').replace(/^0+(?=\d)/, '');
  if (ai.length !== bi.length) {
    return ai.length < bi.length ? -1 : 1;
  }
  if (ai !== bi) {
    return ai < bi ? -1 : 1;
  }
  const width = Math.max(aFrac.length, bFrac.length);
  const af = aFrac.padEnd(width, '0');
  const bf = bFrac.padEnd(width, '0');
  return af === bf ? 0 : af < bf ? -1 : 1;
}

/**
 * A number written out in plain digits: `String(n)`'s digits with any exponent shifted out. For a
 * normal double these are the shortest round-trip digits, the ones the server reads
 * (`BigDecimal.valueOf(double)`), so a number bound compares as the server compares it (a subnormal is
 * skipped, see `decBound`; doc 07 §Commands, #320). `String(1e-8)` is `"1e-8"`, which
 * {@link compareDecimal} mis-ordered; `toFixed` would write the double's binary digits instead
 * (`0.1` → `0.10000000000000000555`).
 */
function plainDigits(n: number): string {
  const text = String(n);
  const e = text.indexOf('e');
  if (e < 0) {
    return text;
  }
  const sign = text.startsWith('-') ? '-' : '';
  const [whole = '', frac = ''] = text.slice(sign.length, e).split('.');
  const digits = whole + frac;
  const point = whole.length + Number(text.slice(e + 1)); // where the decimal point falls in `digits`
  if (point <= 0) {
    return `${sign}0.${'0'.repeat(-point)}${digits}`;
  }
  if (point >= digits.length) {
    return sign + digits + '0'.repeat(point - digits.length);
  }
  return `${sign}${digits.slice(0, point)}.${digits.slice(point)}`;
}

/** Compile one parameter declaration into its client contract (mirrors webui-command ParamValidator). */
export function compileField(declaration: ParamDeclaration): FieldContract {
  const { id, type } = declaration;
  const required = declaration.required ?? false;
  const enumValues = declaration.values ?? [];
  const min = declaration.minimum;
  const max = declaration.maximum;

  // For a `list` param, compile the ELEMENT contract from the same declaration retyped to `items` (so a
  // list of enums reuses `values`, a list of numbers reuses the bounds — per element). `items` must be a
  // scalar (never `list` — no nested lists); anything else leaves the list unsupported (#67).
  const itemType = declaration.items;
  const itemContract =
    type === 'list' && itemType !== undefined && itemType !== 'list'
      ? // Each element must be PRESENT (a list has no holes); the list itself carries the `required` rule.
        compileField({ ...declaration, type: itemType, required: true, items: undefined })
      : undefined;

  const intBound = (bound: number | string | undefined): bigint | undefined =>
    bound === undefined ? undefined : parseInt64(typeof bound === 'number' ? bound : bound.trim());
  // A decimal bound the client cannot read as the server does is SKIPPED, as an unsafe int64 bound is:
  // a non-finite number (a 401-digit integer is Infinity to JSON.parse), an integer-valued number past
  // ±(2^53−1) (rounded by JSON.parse), or a subnormal. Comparing against any of them could refuse values
  // the server accepts; the client is never stricter than the server about a bound (#320).
  const decBound = (bound: number | string | undefined): string | undefined => {
    if (bound === undefined) {
      return undefined;
    }
    if (typeof bound === 'number') {
      const unsafeInteger = Number.isInteger(bound) && !Number.isSafeInteger(bound);
      // A subnormal's shortest digits can differ from Java's: for a one-digit shortest form, JDK 19+
      // `Double.toString` picks the closest two-digit one (5e-324 → 4.9E-324), so skip those too.
      const subnormal = bound !== 0 && Math.abs(bound) < MIN_NORMAL;
      return Number.isFinite(bound) && !unsafeInteger && !subnormal
        ? plainDigits(bound)
        : undefined;
    }
    return bound.trim();
  };

  const validate = (value: unknown): string | undefined => {
    if (isAbsent(value)) {
      return required ? 'is required' : undefined;
    }
    switch (type) {
      case 'string':
        return typeof value === 'string' ? undefined : 'must be text';
      case 'enum':
        if (typeof value !== 'string') {
          return 'must be text';
        }
        return enumValues.includes(value) ? undefined : `must be one of ${enumValues.join(', ')}`;
      case 'bool':
        return typeof value === 'boolean' ? undefined : 'must be true or false';
      case 'int64': {
        const asInt = parseInt64(value);
        if (asInt === undefined) {
          return 'must be a whole number';
        }
        if (asInt < INT64_MIN || asInt > INT64_MAX) {
          return 'is out of range';
        }
        const lo = intBound(min);
        const hi = intBound(max);
        if (lo !== undefined && asInt < lo) {
          return `must be >= ${String(min)}`;
        }
        if (hi !== undefined && asInt > hi) {
          return `must be <= ${String(max)}`;
        }
        return undefined;
      }
      case 'float64': {
        if (typeof value !== 'number' && typeof value !== 'string') {
          return 'must be a number';
        }
        const asNum = typeof value === 'number' ? value : Number(value);
        if (!Number.isFinite(asNum)) {
          return 'must be a finite number';
        }
        if (min !== undefined && asNum < Number(min)) {
          return `must be >= ${String(min)}`;
        }
        if (max !== undefined && asNum > Number(max)) {
          return `must be <= ${String(max)}`;
        }
        return undefined;
      }
      case 'decimal': {
        if (typeof value !== 'string' || !DECIMAL_RE.test(value.trim())) {
          return 'must be a decimal number';
        }
        const text = value.trim();
        const lo = decBound(min);
        const hi = decBound(max);
        if (lo !== undefined && compareDecimal(text, lo) < 0) {
          return `must be >= ${String(min)}`;
        }
        if (hi !== undefined && compareDecimal(text, hi) > 0) {
          return `must be <= ${String(max)}`;
        }
        return undefined;
      }
      case 'timestamp': {
        const millis = value instanceof Date ? value.getTime() : value;
        if (typeof millis !== 'number' || !Number.isInteger(millis)) {
          return 'must be a date/time';
        }
        const micros = BigInt(millis) * 1000n;
        return micros < INT64_MIN || micros > INT64_MAX ? 'is out of range' : undefined;
      }
      case 'list': {
        if (itemContract === undefined) {
          return 'unsupported type'; // a list with no/invalid `items`
        }
        if (!Array.isArray(value)) {
          return 'must be a list';
        }
        if (required && value.length === 0) {
          return 'is required'; // a present-but-empty list doesn't satisfy `required` (needs ≥1 element)
        }
        for (let i = 0; i < value.length; i++) {
          const itemError = itemContract.validate(value[i]);
          if (itemError !== undefined) {
            return `item ${String(i + 1)} ${itemError}`;
          }
        }
        return undefined;
      }
      default:
        return 'unsupported type';
    }
  };

  const toWire = (value: unknown): CommandValue | undefined => {
    if (isAbsent(value)) {
      return undefined; // absent ⇒ omit the param (never fabricate a wire value)
    }
    switch (type) {
      case 'string':
        return { t: 'string', v: String(value) };
      case 'enum':
        return { t: 'enum', v: String(value) };
      case 'bool':
        return { t: 'bool', v: Boolean(value) };
      case 'int64': {
        const asInt = parseInt64(value);
        if (asInt === undefined || asInt < INT64_MIN || asInt > INT64_MAX) {
          throw new Error(`int64 value out of range: ${String(value)}`);
        }
        return { t: 'int64', v: asInt };
      }
      case 'float64':
        return { t: 'float64', v: typeof value === 'number' ? value : Number(value) };
      case 'decimal':
        return { t: 'decimal', v: String(value).trim() }; // emit the normalized text the server parses
      case 'timestamp': {
        const millis = value instanceof Date ? value.getTime() : value;
        if (typeof millis !== 'number' || !Number.isInteger(millis)) {
          throw new Error(`timestamp must be integer epoch millis: ${String(value)}`);
        }
        return { t: 'timestamp', v: BigInt(millis) * 1000n }; // millis → micros
      }
      case 'list': {
        if (itemContract === undefined || !Array.isArray(value)) {
          return undefined;
        }
        // Convert each element through the item contract (validation already passed); an element that
        // converts to nothing (absent) is skipped rather than fabricated.
        const elements: CommandValue[] = [];
        for (const element of value) {
          const wire = itemContract.toWire(element);
          if (wire !== undefined) {
            elements.push(wire);
          }
        }
        return { t: 'list', v: elements };
      }
      default:
        return undefined;
    }
  };

  return { id, type, required, validate, toWire };
}

/** Compile every parameter of a command, keyed by id (form generation + submission use this). */
export function compileFields(declarations: ParamDeclaration[]): Map<string, FieldContract> {
  const byId = new Map<string, FieldContract>();
  for (const declaration of declarations) {
    byId.set(declaration.id, compileField(declaration));
  }
  return byId;
}

/** One rejected parameter: which field and why (mirrors a server `CommandFieldError`). */
export interface ParamError {
  field: string;
  message: string;
}

/** The outcome of building a command's wire params from a values map. `params` holds the converted
 *  values for the params that passed; `errors` lists any that failed. All-or-nothing callers (the bulk
 *  fan-out) proceed only when `errors` is empty. */
export interface BuildParamsResult {
  params: Record<string, CommandValue>;
  errors: ParamError[];
}

/**
 * Build a command's wire params from a values map, validating then converting each declared param through
 * its {@link compileField} contract — so a headless submission (e.g. the per-row bulk fan-out) can't drift
 * from the {@link CommandForm} or the server. An absent optional param is omitted (never fabricated); an
 * invalid or unconvertible value is collected in `errors` and left out of `params`.
 */
export function buildCommandParams(
  declarations: ParamDeclaration[],
  values: Record<string, unknown>
): BuildParamsResult {
  const params: Record<string, CommandValue> = {};
  const errors: ParamError[] = [];
  for (const declaration of declarations) {
    const contract = compileField(declaration);
    const value = values[declaration.id];
    const error = contract.validate(value);
    if (error !== undefined) {
      errors.push({ field: declaration.id, message: error });
      continue;
    }
    try {
      const wire = contract.toWire(value);
      if (wire !== undefined) {
        params[declaration.id] = wire;
      }
    } catch (cause) {
      errors.push({
        field: declaration.id,
        message: cause instanceof Error ? cause.message : 'invalid value',
      });
    }
  }
  return { params, errors };
}
