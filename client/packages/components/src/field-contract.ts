import type { CommandValue } from '@soliscode/connection';

/**
 * A command parameter's carrier type (doc 07 §commands; mirrors the server's compiled
 * {@code FieldType}). {@code enum} carries as a string constrained to {@link ParamDeclaration.values}.
 */
export type ParamType = 'string' | 'enum' | 'int64' | 'float64' | 'decimal' | 'bool' | 'timestamp';

/** One command parameter declaration from the Application Definition (the only source of client rules). */
export interface ParamDeclaration {
  id: string;
  type: ParamType;
  required?: boolean;
  /** Allowed values for an {@code enum} param. */
  values?: string[];
  /** Inclusive numeric bound (a decimal carries its bound as a string for precision). */
  minimum?: number | string;
  maximum?: number | string;
}

/**
 * The compiled client-side contract for one parameter: validation that mirrors the server's rules
 * (forms.md T4 — derived only from the declaration, so client and server can't drift within a metadata
 * version; the server stays authoritative) and {@link toWire} which converts a form value to the exact
 * typed {@link CommandValue} (int64/timestamp → bigint, decimal → string — never IEEE float).
 */
export interface FieldContract {
  readonly id: string;
  readonly type: ParamType;
  readonly required: boolean;
  /** Returns an error message, or undefined when the value passes. */
  validate(value: unknown): string | undefined;
  /** Convert a (valid) form value to its wire carrier. */
  toWire(value: unknown): CommandValue;
}

function isBlank(value: unknown): boolean {
  return value === null || value === undefined || value === '';
}

function toBigInt(value: unknown): bigint | undefined {
  if (typeof value === 'bigint') {
    return value;
  }
  if (typeof value === 'number' && Number.isInteger(value)) {
    return BigInt(value);
  }
  if (typeof value === 'string' && /^-?\d+$/.test(value.trim())) {
    return BigInt(value.trim());
  }
  return undefined;
}

function toNumber(value: unknown): number | undefined {
  if (typeof value === 'number') {
    return value;
  }
  if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value))) {
    return Number(value);
  }
  return undefined;
}

const DECIMAL_RE = /^-?\d+(\.\d+)?$/;

/** Compile one parameter declaration into its client contract (mirrors webui-command ParamValidator). */
export function compileField(declaration: ParamDeclaration): FieldContract {
  const { id, type } = declaration;
  const required = declaration.required ?? false;
  const enumValues = declaration.values ?? [];
  const min = declaration.minimum;
  const max = declaration.maximum;

  const checkNumericBounds = (numeric: number): string | undefined => {
    if (min !== undefined && numeric < Number(min)) {
      return `must be >= ${String(min)}`;
    }
    if (max !== undefined && numeric > Number(max)) {
      return `must be <= ${String(max)}`;
    }
    return undefined;
  };

  const validate = (value: unknown): string | undefined => {
    if (isBlank(value)) {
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
        const asInt = toBigInt(value);
        if (asInt === undefined) {
          return 'must be a whole number';
        }
        return checkNumericBounds(Number(asInt));
      }
      case 'float64': {
        const asNum = toNumber(value);
        if (asNum === undefined || !Number.isFinite(asNum)) {
          return 'must be a number';
        }
        return checkNumericBounds(asNum);
      }
      case 'decimal': {
        const text = typeof value === 'number' ? String(value) : value;
        if (typeof text !== 'string' || !DECIMAL_RE.test(text.trim())) {
          return 'must be a decimal number';
        }
        return checkNumericBounds(Number(text));
      }
      case 'timestamp':
        return toNumber(value instanceof Date ? value.getTime() : value) === undefined
          ? 'must be a date/time'
          : undefined;
      default:
        return 'unsupported type';
    }
  };

  const toWire = (value: unknown): CommandValue => {
    switch (type) {
      case 'string':
        return { t: 'string', v: String(value) };
      case 'enum':
        return { t: 'enum', v: String(value) };
      case 'bool':
        return { t: 'bool', v: Boolean(value) };
      case 'int64':
        return { t: 'int64', v: toBigInt(value) ?? 0n };
      case 'float64':
        return { t: 'float64', v: toNumber(value) ?? 0 };
      case 'decimal':
        return { t: 'decimal', v: typeof value === 'number' ? String(value) : String(value) };
      case 'timestamp': {
        const millis = value instanceof Date ? value.getTime() : (toNumber(value) ?? 0);
        return { t: 'timestamp', v: BigInt(Math.trunc(millis)) * 1000n }; // millis → micros
      }
      default:
        return { t: 'string', v: String(value) };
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
