/**
 * The resolved menu for one surface (ADR-0029 §5, #148 slice 3): members in, an ordered tree of
 * submenus, items and separators out.
 *
 * Kept separate from every renderer on purpose. The ordering rule has four clauses and a tie-break
 * that §5 pins with a fixture precisely because two documents differing only in declaration order must
 * not render differently; a rule that lives inside three components is a rule that will be three rules.
 * This is also the shape the cross-language corpus asserts — the client-only half of the contract, as
 * `metadata/vectors/expr/` already does for evaluation.
 */
import type { ActionModel, ActionScope } from './interpreter.js';
import type { ScopedAction } from './action-placement.js';

/** How deep a menu path may nest — mirrors the server's `ActionMenus.MAX_DEPTH`. */
const MAX_MENU_DEPTH = 4;

interface MenuItemNode {
  kind: 'item';
  action: ActionModel;
  /** The scope the action was declared at, for a renderer that needs the invocation context. */
  scope: ActionScope['kind'];
}
interface MenuSeparatorNode {
  kind: 'separator';
}
interface MenuSubmenuNode {
  kind: 'submenu';
  /** The path segment that names this node. Never a `label` — see {@link splitMenuPath}. */
  title: string;
  children: MenuNode[];
}
export type MenuNode = MenuItemNode | MenuSeparatorNode | MenuSubmenuNode;

/**
 * What counts as blank in a menu segment — the SAME codepoints the server spells out, and spelled here
 * rather than delegated to `trim()` for the reason #141 exists.
 *
 * These do not agree by default, which I measured rather than assumed: `"\u00A0".trim() === ""` is
 * **true** in JavaScript and `"\u00A0".isBlank()` is **false** in Java (likewise U+2007, U+202F,
 * U+FEFF); `U+001C`-`U+001F` fail the other way. Delegating would have let `"A/\u00A0/B"` publish on
 * the server and be rejected here, so the action's menu entry would vanish with no diagnostic anywhere.
 *
 * The set is the union of both notions **plus U+0085 (NEL)**, which neither language calls blank and
 * which renders as nothing — included deliberately, and called out because "the union" was the claim
 * until a review checked it codepoint by codepoint and found the extra one.
 */
// The control characters are deliberate — U+0009-U+000D and U+001C-U+001F are exactly where the two
// languages disagree, so `no-control-regex` is disabled for the two lines that encode the agreement.
const BLANK_CLASS =
  '[\\u0009-\\u000D\\u001C-\\u0020\\u0085\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF]';
const BLANK_SEGMENT = new RegExp(`^${BLANK_CLASS}*$`);
const EDGE_BLANK = new RegExp(`^${BLANK_CLASS}+|${BLANK_CLASS}+$`, 'g');

/**
 * Split a `menuLocation`, or return null when it is malformed.
 *
 * The mirror of the server's `ActionMenus.segments`: at least one segment, no leading/trailing
 * separator, no blank segment, depth-capped — with the blank rule written in codepoints on both sides.
 */
export function splitMenuPath(path: string): string[] | null {
  if (path === '' || path.startsWith('/') || path.endsWith('/')) {
    return null;
  }
  const parts = path.split('/');
  if (parts.length > MAX_MENU_DEPTH || parts.some((p) => BLANK_SEGMENT.test(p))) {
    return null;
  }
  return parts.map((p) => p.replace(EDGE_BLANK, ''));
}

/** Nearest-scope-first, the same precedence ADR-0019 uses for name resolution. */
const SCOPE_RANK: Record<string, number> = { row: 0, view: 1, panel: 2, global: 3, menu: 4 };

interface Entry {
  path: string[];
  member: ScopedAction;
  index: number;
}

/**
 * The §5 sort, in order: `menuGroup` lexicographically (ungrouped last), then `menuOrder` (unordered
 * last), then **nearest scope**, then declaration order.
 *
 * The last two clauses are not decoration. Two actions can collide on group and order most easily when
 * one is inherited and one is own-scope, and without a stated tie-break two documents differing only in
 * declaration order would render differently for no visible reason.
 */
function compare(a: Entry, b: Entry): number {
  const ga = a.member.action.menuGroup;
  const gb = b.member.action.menuGroup;
  if (ga !== gb) {
    if (ga === undefined) {
      return 1;
    }
    if (gb === undefined) {
      return -1;
    }
    return ga < gb ? -1 : 1;
  }
  const oa = a.member.action.menuOrder;
  const ob = b.member.action.menuOrder;
  if (oa !== ob) {
    if (oa === undefined) {
      return 1;
    }
    if (ob === undefined) {
      return -1;
    }
    return oa - ob;
  }
  const sa = SCOPE_RANK[a.member.scope] ?? SCOPE_RANK['menu'] ?? 4;
  const sb = SCOPE_RANK[b.member.scope] ?? SCOPE_RANK['menu'] ?? 4;
  return sa === sb ? a.index - b.index : sa - sb;
}

/** The group an entry sorts in, for deciding where a separator goes. */
const groupOf = (e: Entry): string => e.member.action.menuGroup ?? '￿';

/**
 * Build one level: entries whose path has a single remaining segment become items, the rest are
 * gathered into submenus by their next segment. A submenu takes the sort position of its
 * FIRST-SORTING member, so a group/order declared on the actions inside it places the submenu too —
 * there is no separate field for ordering a node, and inventing one would be a second vocabulary.
 */
function level(entries: Entry[], depth: number): MenuNode[] {
  const sorted = [...entries].sort(compare);
  const out: MenuNode[] = [];
  const emitted = new Set<string>();
  let lastGroup: string | undefined;
  for (const entry of sorted) {
    const segment = entry.path[depth];
    if (segment === undefined) {
      continue;
    }
    const isLeaf = entry.path.length === depth + 1;
    const key = isLeaf ? `#${String(entry.index)}` : `>${segment}`;
    if (emitted.has(key)) {
      continue; // a submenu already emitted at its first-sorting member's position
    }
    emitted.add(key);
    const group = groupOf(entry);
    if (lastGroup !== undefined && group !== lastGroup) {
      out.push({ kind: 'separator' });
    }
    lastGroup = group;
    if (isLeaf) {
      out.push({ kind: 'item', action: entry.member.action, scope: entry.member.scope });
    } else {
      out.push({
        kind: 'submenu',
        title: segment,
        children: level(
          sorted.filter((e) => e.path.length > depth + 1 && e.path[depth] === segment),
          depth + 1
        ),
      });
    }
  }
  return out;
}

/**
 * The menu a surface renders, from the members it resolved.
 *
 * A member with no `menuLocation`, or a malformed one, is **kept out of the menu but not dropped from
 * the model** — publish is the enforcement point for the required field, and dropping the action here
 * would also remove it from its toolbar and from any pin list naming it, so an authoring slip would
 * amputate a working affordance (ADR-0029 §5 as gated).
 */
export function buildMenu(members: readonly ScopedAction[]): MenuNode[] {
  const entries: Entry[] = [];
  members.forEach((member, index) => {
    const raw = member.action.menuLocation;
    if (raw === undefined) {
      return;
    }
    const path = splitMenuPath(raw);
    if (path !== null) {
      entries.push({ path, member, index });
    }
  });
  return level(entries, 0);
}

/** Flatten a resolved menu to the compact shape the cross-language corpus asserts. */
export function describeMenu(nodes: readonly MenuNode[]): string[] {
  return nodes.flatMap((node) => {
    if (node.kind === 'separator') {
      return ['---'];
    }
    if (node.kind === 'item') {
      return [node.action.id];
    }
    return [`${node.title}[`, ...describeMenu(node.children), ']'];
  });
}
