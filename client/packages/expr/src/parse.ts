/**
 * The action-expression parser (ADR-0019 Phase B): a hand-written tokenizer + precedence-climbing parser
 * producing the {@link Node} AST. Fails closed — any malformed source throws {@link ExprParseError}, so a
 * caller drops the offending action at interpret time rather than rendering a half-working guard.
 */
import type { BinaryOp, Node } from './ast.js';

/** Thrown for any un-parseable source; carries the character offset for diagnostics. */
export class ExprParseError extends Error {
  readonly position: number;

  constructor(message: string, position: number) {
    super(`expression parse error at ${String(position)}: ${message}`);
    this.name = 'ExprParseError';
    this.position = position;
  }
}

/** The built-in functions the grammar recognizes; anything else is a parse error (a metadata typo). */
const FUNCTIONS = new Set(['size', 'has']);

// Bounds on metadata-authored source, so a pathological expression can't exhaust the stack/CPU: a guard
// is a short predicate, never a program.
const MAX_SOURCE_LENGTH = 2000;
const MAX_DEPTH = 256;

interface Token {
  type: 'num' | 'str' | 'ident' | 'op' | 'eof';
  value: string;
  pos: number;
}

// Multi-character operators first so the scanner is greedy (`==` before `=`, `<=` before `<`).
const OPERATORS = [
  '==',
  '!=',
  '<=',
  '>=',
  '&&',
  '||',
  '(',
  ')',
  '[',
  ']',
  '.',
  ',',
  '!',
  '<',
  '>',
  '+',
  '-',
  '*',
  '/',
  '%',
];

function tokenize(src: string): Token[] {
  if (src.length > MAX_SOURCE_LENGTH) {
    throw new ExprParseError(`expression exceeds ${String(MAX_SOURCE_LENGTH)} characters`, 0);
  }
  const tokens: Token[] = [];
  let i = 0;
  while (i < src.length) {
    const ch = src[i] ?? '';
    if (/\s/.test(ch)) {
      i += 1;
      continue;
    }
    if (/[0-9]/.test(ch) || (ch === '.' && /[0-9]/.test(src[i + 1] ?? ''))) {
      const start = i;
      while (i < src.length && /[0-9.]/.test(src[i] ?? '')) {
        i += 1;
      }
      const value = src.slice(start, i);
      if ((value.match(/\./g) ?? []).length > 1) {
        throw new ExprParseError(`invalid number "${value}"`, start);
      }
      tokens.push({ type: 'num', value, pos: start });
      continue;
    }
    if (ch === '"' || ch === "'") {
      const start = i;
      i += 1;
      let value = '';
      while (i < src.length && src[i] !== ch) {
        if (src[i] === '\\') {
          const next = src[i + 1] ?? '';
          value += next === 'n' ? '\n' : next === 't' ? '\t' : next;
          i += 2;
          continue;
        }
        value += src[i] ?? '';
        i += 1;
      }
      if (i >= src.length) {
        throw new ExprParseError('unterminated string', start);
      }
      i += 1; // closing quote
      tokens.push({ type: 'str', value, pos: start });
      continue;
    }
    if (/[A-Za-z_]/.test(ch)) {
      const start = i;
      while (i < src.length && /[A-Za-z0-9_]/.test(src[i] ?? '')) {
        i += 1;
      }
      tokens.push({ type: 'ident', value: src.slice(start, i), pos: start });
      continue;
    }
    const op = OPERATORS.find((o) => src.startsWith(o, i));
    if (op === undefined) {
      throw new ExprParseError(`unexpected character "${ch}"`, i);
    }
    tokens.push({ type: 'op', value: op, pos: i });
    i += op.length;
  }
  tokens.push({ type: 'eof', value: '', pos: src.length });
  return tokens;
}

// Binary operators by precedence (lowest binds loosest). `in` is a keyword operator (an `ident` token).
const BINARY_LEVELS: BinaryOp[][] = [
  ['||'],
  ['&&'],
  ['==', '!='],
  ['<', '<=', '>', '>=', 'in'],
  ['+', '-'],
  ['*', '/', '%'],
];

class Parser {
  private pos = 0;
  private depth = 0;

  constructor(private readonly tokens: Token[]) {}

  parse(): Node {
    const node = this.expression(0);
    const tok = this.peek();
    if (tok.type !== 'eof') {
      throw new ExprParseError(`unexpected "${tok.value}"`, tok.pos);
    }
    return node;
  }

  private peek(): Token {
    return this.tokens[this.pos] ?? { type: 'eof', value: '', pos: -1 };
  }

  private next(): Token {
    const tok = this.peek();
    this.pos += 1;
    return tok;
  }

  private isOp(value: string): boolean {
    const tok = this.peek();
    return tok.type === 'op' && tok.value === value;
  }

  /** True when the cursor is on the binary operator `op` (an `op` token, or the `in` keyword ident). */
  private isBinary(op: BinaryOp): boolean {
    const tok = this.peek();
    return op === 'in'
      ? tok.type === 'ident' && tok.value === 'in'
      : tok.type === 'op' && tok.value === op;
  }

  private expression(level: number): Node {
    // Bound recursion depth (nested groups/lists/operators) so a pathological expression can't overflow
    // the stack. Every descent counts; the finally restores it for sibling parses.
    this.depth += 1;
    if (this.depth > MAX_DEPTH) {
      throw new ExprParseError('expression is too deeply nested', this.peek().pos);
    }
    try {
      if (level >= BINARY_LEVELS.length) {
        return this.unary();
      }
      let left = this.expression(level + 1);
      const ops = BINARY_LEVELS[level] ?? [];
      for (;;) {
        const op = ops.find((o) => this.isBinary(o));
        if (op === undefined) {
          break;
        }
        this.next();
        const right = this.expression(level + 1);
        left = { kind: 'binary', op, left, right };
      }
      return left;
    } finally {
      this.depth -= 1;
    }
  }

  private unary(): Node {
    if (this.isOp('!') || this.isOp('-')) {
      const op = this.next().value as '!' | '-';
      return { kind: 'unary', op, operand: this.unary() };
    }
    return this.postfix();
  }

  private postfix(): Node {
    let node = this.primary();
    for (;;) {
      if (this.isOp('.')) {
        this.next();
        const prop = this.next();
        if (prop.type !== 'ident') {
          throw new ExprParseError('expected a property name after "."', prop.pos);
        }
        node = { kind: 'member', object: node, property: prop.value };
      } else if (this.isOp('[')) {
        this.next();
        const index = this.expression(0);
        this.expect(']');
        node = { kind: 'index', object: node, index };
      } else {
        return node;
      }
    }
  }

  private primary(): Node {
    const tok = this.next();
    if (tok.type === 'num') {
      return { kind: 'num', value: Number(tok.value) };
    }
    if (tok.type === 'str') {
      return { kind: 'str', value: tok.value };
    }
    if (tok.type === 'op' && tok.value === '(') {
      const node = this.expression(0);
      this.expect(')');
      return node;
    }
    if (tok.type === 'op' && tok.value === '[') {
      return this.list();
    }
    if (tok.type === 'ident') {
      if (tok.value === 'true' || tok.value === 'false') {
        return { kind: 'bool', value: tok.value === 'true' };
      }
      if (tok.value === 'null') {
        return { kind: 'null' };
      }
      if (this.isOp('(')) {
        return this.call(tok.value, tok.pos);
      }
      return { kind: 'ident', name: tok.value };
    }
    throw new ExprParseError(`unexpected "${tok.value || 'end of input'}"`, tok.pos);
  }

  private list(): Node {
    const elements: Node[] = [];
    if (!this.isOp(']')) {
      do {
        elements.push(this.expression(0));
      } while (this.consume(','));
    }
    this.expect(']');
    return { kind: 'list', elements };
  }

  private call(name: string, pos: number): Node {
    if (!FUNCTIONS.has(name)) {
      throw new ExprParseError(`unknown function "${name}"`, pos);
    }
    this.expect('(');
    const args: Node[] = [];
    if (!this.isOp(')')) {
      do {
        args.push(this.expression(0));
      } while (this.consume(','));
    }
    this.expect(')');
    if (args.length !== 1) {
      throw new ExprParseError(`${name}() takes exactly one argument`, pos);
    }
    // `has(x)` tests member/index PRESENCE, so its argument must be a member/index node — a resolved value
    // can't distinguish "missing" from "present but null".
    const arg = args[0];
    if (name === 'has' && arg !== undefined && arg.kind !== 'member' && arg.kind !== 'index') {
      throw new ExprParseError(
        'has() requires a member or index expression, e.g. has(row.qty)',
        pos
      );
    }
    return { kind: 'call', callee: name, args };
  }

  private consume(op: string): boolean {
    if (this.isOp(op)) {
      this.next();
      return true;
    }
    return false;
  }

  private expect(op: string): void {
    const tok = this.next();
    if (tok.type !== 'op' || tok.value !== op) {
      throw new ExprParseError(
        `expected "${op}" but found "${tok.value || 'end of input'}"`,
        tok.pos
      );
    }
  }
}

/** Parse an action-expression source into its AST, or throw {@link ExprParseError}. */
export function parse(source: string): Node {
  return new Parser(tokenize(source)).parse();
}
