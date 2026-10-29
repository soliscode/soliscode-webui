/**
 * Free-identifier analysis over the action-expression AST (ADR-0019 Phase B). {@link referencesRoot}
 * answers "does this expression read variable `<root>`" by a structural walk — used by array bulk (#67
 * slice 3) to classify a list-param `bind` as **row-dependent** (`row.*` ⇒ collect once per selected row)
 * versus a **whole-array** expression (`selection.keys` ⇒ evaluate once, must yield an array). A member/
 * index chain contributes only its base identifier (properties are strings, not idents), so `foo.row` does
 * NOT reference `row`, and a builtin callee (`size`/`has`) is not an identifier either.
 */
import type { Node } from './ast.js';
import type { CompiledExpr } from './evaluate.js';
import { parse } from './parse.js';

/**
 * Whether a compiled expression references the given root identifier (e.g. `row` ⇒ row-dependent). Re-parses
 * the expression's source (cheap, off the hot path); a source that somehow fails to re-parse is treated as
 * not referencing it — fail-closed to the "evaluate once" branch rather than throwing at invoke time.
 */
export function referencesRoot(expr: CompiledExpr, root: string): boolean {
  try {
    const roots = new Set<string>();
    collect(parse(expr.source), roots);
    return roots.has(root);
  } catch {
    return false;
  }
}

/**
 * Every free root the expression reads, sorted (#299, ADR-0048 D2): a member chain contributes its base
 * identifier, and a builtin callee or a keyword literal is not an identifier. The Java twin is
 * `ExprParser.rootsOf`; `metadata/vectors/expr-roots/roots.json` pins the pair. A source that fails to
 * re-parse answers the empty list.
 */
export function rootsOf(expr: CompiledExpr): string[] {
  try {
    const roots = new Set<string>();
    collect(parse(expr.source), roots);
    return [...roots].sort();
  } catch {
    return [];
  }
}

function collect(node: Node, roots: Set<string>): void {
  switch (node.kind) {
    case 'ident':
      roots.add(node.name);
      return;
    case 'member':
      collect(node.object, roots);
      return;
    case 'index':
      collect(node.object, roots);
      collect(node.index, roots);
      return;
    case 'call':
      for (const arg of node.args) {
        collect(arg, roots);
      }
      return;
    case 'list':
      for (const element of node.elements) {
        collect(element, roots);
      }
      return;
    case 'unary':
      collect(node.operand, roots);
      return;
    case 'binary':
      collect(node.left, roots);
      collect(node.right, roots);
      return;
    default:
      return; // literals: num / str / bool / null carry no identifier
  }
}

/**
 * The properties an expression reads directly off `root` — `{ status, qty }` for
 * `row.status == 'OPEN' && row.qty > 0`.
 *
 * `undefined` means **"cannot be determined, assume it reads everything"**, and that is the answer for
 * any access the AST cannot resolve statically: a computed index (`row[col]`), or `row` used as a whole
 * value (`has(row)`, `size(row)`). Callers memoize on the returned set, so a wrong *narrow* answer would
 * skip a re-evaluation that was needed — the fail direction has to be "re-evaluate", never "assume
 * nothing changed".
 *
 * Off the hot path by construction: callers resolve this ONCE per compiled expression, not per row.
 */
export function memberPathsOf(expr: CompiledExpr, root: string): Set<string> | undefined {
  try {
    const paths = new Set<string>();
    return walk(parse(expr.source), root, paths) ? paths : undefined;
  } catch {
    return undefined; // unparseable ⇒ unknown ⇒ re-evaluate always
  }
}

/** Collect `root.<prop>` reads; returns false as soon as an unresolvable use of `root` is seen. */
function walk(node: Node, root: string, paths: Set<string>): boolean {
  switch (node.kind) {
    case 'ident':
      // A bare `root` (not the base of a member access) is the whole object — unknowable.
      return node.name !== root;
    case 'member':
      if (node.object.kind === 'ident' && node.object.name === root) {
        paths.add(node.property);
        return true;
      }
      return walk(node.object, root, paths);
    case 'index':
      // `root[expr]` names a property only known at runtime.
      if (node.object.kind === 'ident' && node.object.name === root) {
        return false;
      }
      return walk(node.object, root, paths) && walk(node.index, root, paths);
    case 'call':
      return node.args.every((arg) => walk(arg, root, paths));
    case 'list':
      return node.elements.every((element) => walk(element, root, paths));
    case 'unary':
      return walk(node.operand, root, paths);
    case 'binary':
      return walk(node.left, root, paths) && walk(node.right, root, paths);
    default:
      return true; // a literal reads nothing
  }
}
