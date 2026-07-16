/**
 * The action-expression evaluator (ADR-0019 Phase B): a tree-walk over the {@link Node} AST against a
 * plain context object. Pure and total in the sense that {@link CompiledExpr.bool} never throws — a
 * runtime type error (member access on a scalar, arithmetic on a string, …) resolves the guard to
 * `false` (`enabledWhen`→disabled, `visibleWhen`→hidden), so partial/typo'd metadata fails closed.
 */
import type { Node } from './ast.js';
import { parse } from './parse.js';

/** The value domain of an expression: scalars and (nested) lists. `eval` may also surface a context object mid-walk. */
export type ExprValue = number | string | boolean | null | ExprValue[];

/** The context an expression reads from — a plain record of the surrounding runtime state (selection, row, …). */
export type ExprContext = Record<string, unknown>;

/** Thrown internally on a type error during a walk; callers use {@link CompiledExpr.bool} which swallows it. */
export class ExprRuntimeError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'ExprRuntimeError';
  }
}

export interface CompiledExpr {
  /** The original source, for diagnostics. */
  readonly source: string;
  /** Evaluate to the raw resolved value; throws {@link ExprRuntimeError} on a type error. */
  eval(ctx: ExprContext): unknown;
  /** Evaluate as a guard: a runtime error or a falsey result yields `false`, never throws. */
  bool(ctx: ExprContext): boolean;
}

function isRecord(v: unknown): v is Record<string, unknown> {
  return typeof v === 'object' && v !== null && !Array.isArray(v);
}

// Prototype-sensitive names are never readable/observable — the evaluator must not reach past the ctx
// object into the prototype chain (a guard could otherwise see `constructor`/`__proto__`/`toString` and
// evaluate true unexpectedly). Reads are OWN-property only, and these names are blocked outright.
const FORBIDDEN_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

/** Read an OWN property (never an inherited/prototype one); a forbidden or missing key resolves to undefined. */
function ownGet(base: Record<string, unknown>, key: string): unknown {
  return !FORBIDDEN_KEYS.has(key) && Object.hasOwn(base, key) ? base[key] : undefined;
}

/** Presence of an OWN property (never inherited); a forbidden key is treated as absent. */
function ownHas(base: Record<string, unknown>, key: string): boolean {
  return !FORBIDDEN_KEYS.has(key) && Object.hasOwn(base, key);
}

/** The grammar's truthiness: booleans as-is; empty string/array/0/null/undefined are false; objects are true. */
function truthy(v: unknown): boolean {
  if (typeof v === 'boolean') {
    return v;
  }
  if (typeof v === 'number') {
    return v !== 0 && !Number.isNaN(v);
  }
  if (typeof v === 'string' || Array.isArray(v)) {
    return v.length > 0;
  }
  return v !== null && v !== undefined;
}

function asNumber(v: unknown, op: string): number {
  if (typeof v !== 'number') {
    throw new ExprRuntimeError(`operator "${op}" requires a number, got ${describe(v)}`);
  }
  return v;
}

function describe(v: unknown): string {
  if (v === null) {
    return 'null';
  }
  if (Array.isArray(v)) {
    return 'list';
  }
  return typeof v;
}

function equals(a: unknown, b: unknown): boolean {
  if (Array.isArray(a) && Array.isArray(b)) {
    return a.length === b.length && a.every((el, i) => equals(el, b[i]));
  }
  return a === b;
}

function compare(op: string, a: unknown, b: unknown): boolean {
  if (typeof a === 'number' && typeof b === 'number') {
    return op === '<' ? a < b : op === '<=' ? a <= b : op === '>' ? a > b : a >= b;
  }
  if (typeof a === 'string' && typeof b === 'string') {
    return op === '<' ? a < b : op === '<=' ? a <= b : op === '>' ? a > b : a >= b;
  }
  throw new ExprRuntimeError(`operator "${op}" needs two numbers or two strings`);
}

/** Presence of the leaf member/index the AST node names — distinct from a truthiness check on its value. */
function hasPresence(arg: Node, ctx: ExprContext): boolean {
  if (arg.kind === 'member') {
    const base = evalNode(arg.object, ctx);
    return isRecord(base) && ownHas(base, arg.property);
  }
  if (arg.kind === 'index') {
    const base = evalNode(arg.object, ctx);
    const idx = evalNode(arg.index, ctx);
    if (Array.isArray(base)) {
      return typeof idx === 'number' && Number.isInteger(idx) && idx >= 0 && idx < base.length;
    }
    if (isRecord(base)) {
      return ownHas(base, String(idx));
    }
    return false;
  }
  return false; // the parser guarantees has() args are member/index; belt-and-suspenders
}

function evalNode(node: Node, ctx: ExprContext): unknown {
  switch (node.kind) {
    case 'num':
    case 'str':
    case 'bool':
      return node.value;
    case 'null':
      return null;
    case 'ident':
      return ownGet(ctx, node.name);
    case 'list':
      return node.elements.map((el) => evalNode(el, ctx));
    case 'member': {
      const base = evalNode(node.object, ctx);
      if (!isRecord(base)) {
        throw new ExprRuntimeError(`cannot read "${node.property}" of ${describe(base)}`);
      }
      return ownGet(base, node.property);
    }
    case 'index': {
      const base = evalNode(node.object, ctx);
      const idx = evalNode(node.index, ctx);
      if (Array.isArray(base)) {
        // List indexing is by a non-negative integer only; anything else is out of range → undefined.
        return typeof idx === 'number' && Number.isInteger(idx) && idx >= 0 ? base[idx] : undefined;
      }
      if (isRecord(base)) {
        return ownGet(base, String(idx));
      }
      throw new ExprRuntimeError(`cannot index ${describe(base)}`);
    }
    case 'call':
      return evalCall(node.callee, node.args, ctx);
    case 'unary':
      return node.op === '!'
        ? !truthy(evalNode(node.operand, ctx))
        : -asNumber(evalNode(node.operand, ctx), '-');
    case 'binary':
      return evalBinary(node, ctx);
  }
}

function evalCall(callee: string, args: Node[], ctx: ExprContext): unknown {
  const arg = args[0];
  if (arg === undefined) {
    throw new ExprRuntimeError(`${callee}() missing its argument`);
  }
  if (callee === 'has') {
    return hasPresence(arg, ctx);
  }
  // size(x): length of a string/list, or the key count of an object.
  const v = evalNode(arg, ctx);
  if (typeof v === 'string' || Array.isArray(v)) {
    return v.length;
  }
  if (isRecord(v)) {
    return Object.keys(v).length;
  }
  throw new ExprRuntimeError(`size() needs a string, list, or object, got ${describe(v)}`);
}

function evalBinary(node: { op: string; left: Node; right: Node }, ctx: ExprContext): unknown {
  // Short-circuit logical operators evaluate the right side only when needed.
  if (node.op === '&&') {
    return truthy(evalNode(node.left, ctx)) && truthy(evalNode(node.right, ctx));
  }
  if (node.op === '||') {
    return truthy(evalNode(node.left, ctx)) || truthy(evalNode(node.right, ctx));
  }
  const left = evalNode(node.left, ctx);
  const right = evalNode(node.right, ctx);
  switch (node.op) {
    case '==':
      return equals(left, right);
    case '!=':
      return !equals(left, right);
    case '<':
    case '<=':
    case '>':
    case '>=':
      return compare(node.op, left, right);
    case 'in':
      return isIn(left, right);
    case '+':
      if (typeof left === 'string' && typeof right === 'string') {
        return left + right;
      }
      return asNumber(left, '+') + asNumber(right, '+');
    case '-':
      return asNumber(left, '-') - asNumber(right, '-');
    case '*':
      return asNumber(left, '*') * asNumber(right, '*');
    case '/':
      return asNumber(left, '/') / asNumber(right, '/');
    case '%':
      return asNumber(left, '%') % asNumber(right, '%');
    default:
      throw new ExprRuntimeError(`unknown operator "${node.op}"`);
  }
}

function isIn(needle: unknown, haystack: unknown): boolean {
  if (Array.isArray(haystack)) {
    return haystack.some((el) => equals(el, needle));
  }
  if (typeof haystack === 'string') {
    return typeof needle === 'string' && haystack.includes(needle);
  }
  if (isRecord(haystack)) {
    return ownHas(haystack, String(needle));
  }
  throw new ExprRuntimeError(`operator "in" needs a list, string, or object on the right`);
}

/** Parse + wrap a source string as a reusable {@link CompiledExpr}. Throws `ExprParseError` on a syntax error. */
export function compile(source: string): CompiledExpr {
  const ast = parse(source);
  return {
    source,
    eval: (ctx) => evalNode(ast, ctx),
    // A guard NEVER throws: any evaluation failure — a type error, or an unexpected throw from a
    // getter-backed/hostile context — fails closed to `false` rather than crashing the surface.
    bool: (ctx) => {
      try {
        return truthy(evalNode(ast, ctx));
      } catch {
        return false;
      }
    },
  };
}
