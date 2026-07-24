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
