/**
 * The action-expression AST (ADR-0019 Phase B). A tiny, safe expression grammar — literals, member/
 * index access, unary/binary operators, list literals, and the built-in functions `size`/`has`. This is
 * a *documented subset*, NOT spec-CEL; there is no lambda, no arbitrary property assignment, and no host
 * function access, so evaluation can never reach outside the supplied context object.
 */
type Literal =
  | { kind: 'num'; value: number }
  | { kind: 'str'; value: string }
  | { kind: 'bool'; value: boolean }
  | { kind: 'null' };

type UnaryOp = '!' | '-';
export type BinaryOp =
  | '||'
  | '&&'
  | '=='
  | '!='
  | '<'
  | '<='
  | '>'
  | '>='
  | 'in'
  | '+'
  | '-'
  | '*'
  | '/'
  | '%';

export type Node =
  | Literal
  | { kind: 'ident'; name: string }
  | { kind: 'member'; object: Node; property: string }
  | { kind: 'index'; object: Node; index: Node }
  | { kind: 'call'; callee: string; args: Node[] }
  | { kind: 'list'; elements: Node[] }
  | { kind: 'unary'; op: UnaryOp; operand: Node }
  | { kind: 'binary'; op: BinaryOp; left: Node; right: Node };
