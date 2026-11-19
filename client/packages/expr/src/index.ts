/**
 * @soliscode/expr — the action-expression subset (ADR-0019 Phase B). A safe, dependency-free evaluator
 * for `enabledWhen`/`visibleWhen` action guards and `bind` expressions. NOT spec-CEL: a documented
 * minimal grammar with no `eval`, no host functions, and no reach outside the supplied context object.
 *
 * Usage: `compile(src)` once (throws {@link ExprParseError} on a syntax error → drop the action), then
 * `.bool(ctx)` per evaluation for a guard (a runtime type error resolves to `false`).
 */
export type { Node } from './ast.js';
export { parse, ExprParseError } from './parse.js';
export { referencesRoot, memberPathsOf, rootsOf } from './roots.js';
export {
  BUDGET_LIMIT,
  compile,
  ExprBudgetError,
  ExprRuntimeError,
  type CompileOptions,
  type CompiledExpr,
  type ExprContext,
  type ExprValue,
} from './evaluate.js';
