/**
 * The app menu bar's top level (ADR-0029 §5 as gated, #148 slice 3) — where `menus[]` and
 * `menuLocation` finally become one vocabulary.
 *
 * Segment 1 of a global action's path addresses a top-level menu **by title**, not by id: §5 promises
 * that no existing `menuLocation` value changes meaning, and matching by id would break that promise
 * for every document already carrying one.
 */
import type { ActionModel, MenuModel } from './interpreter.js';
import type { ScopedAction } from './action-placement.js';
import { buildMenu, splitMenuPath, type MenuNode } from './menu-model.js';

/** A top-level entry in the bar: either a menu with a dropdown, or a single action rendered inline. */
interface BarMenu {
  kind: 'menu';
  id: string;
  title: string;
  nodes: MenuNode[];
}
interface BarAction {
  kind: 'action';
  action: ActionModel;
}
export type BarEntry = BarMenu | BarAction;

/**
 * Build the bar.
 *
 * A **single-segment** path puts the action directly in the bar, which is what global actions do today
 * and therefore the reading that changes least; a longer path nests under a menu titled by segment 1.
 * The two cannot collide, because a path that is both a leaf and a branch in one surface is a publish
 * error.
 *
 * Within a menu, **lowered `legacy-menu:*` items come first in their declared order, then authored
 * actions by group and order**. That is an exception, stated rather than derived: lowered items carry
 * no `menuGroup`, and §5's default sorts ungrouped items *after* grouped ones, so deriving it would put
 * a document's own menu items last. The tie-break cannot separate the two populations either — `menu`
 * scope is not in `global`'s inheritance chain, and registration order puts globals first.
 */
export function buildMenuBar(
  menus: readonly MenuModel[],
  lowered: (id: string) => ActionModel | undefined,
  globals: readonly ScopedAction[]
): BarEntry[] {
  const byTitle = new Map<string, BarMenu>();
  const entries: BarEntry[] = [];

  // Declared `menus[]` first, in document order, each seeded with its lowered items.
  for (const menu of menus) {
    const nodes: MenuNode[] = [];
    for (const item of menu.items) {
      if (item.actionId === undefined) {
        if (item.type === 'separator') {
          nodes.push({ kind: 'separator' });
        }
        continue;
      }
      const action = lowered(item.actionId);
      if (action !== undefined) {
        nodes.push({ kind: 'item', action, scope: 'menu' });
      }
    }
    const bar: BarMenu = { kind: 'menu', id: menu.id, title: menu.title, nodes };
    entries.push(bar);
    // First declaration wins a title, so a second menu with the same title keeps its own dropdown
    // rather than silently absorbing another's actions.
    if (!byTitle.has(menu.title)) {
      byTitle.set(menu.title, bar);
    }
  }

  // Then the authored actions. A menu brought into existence by a `menuLocation` is appended in
  // first-referencing-action order, after every declared one.
  const direct: ScopedAction[] = [];
  const nested = new Map<string, ScopedAction[]>();
  for (const member of globals) {
    const raw = member.action.menuLocation;
    const path = raw === undefined ? null : splitMenuPath(raw);
    if (path === null) {
      continue; // publish rejects it; the action keeps its other surfaces (§5 as gated)
    }
    if (path.length === 1) {
      direct.push(member);
      continue;
    }
    const list = nested.get(path[0] as string);
    if (list === undefined) {
      nested.set(path[0] as string, [member]);
    } else {
      list.push(member);
    }
  }

  for (const [title, members] of nested) {
    // Re-root each member's path one segment down, so the menu's own tree is built from the rest.
    const rerooted = members.map((m) => ({
      ...m,
      action: {
        ...m.action,
        menuLocation: (splitMenuPath(m.action.menuLocation ?? '') ?? []).slice(1).join('/'),
      },
    }));
    const nodes = buildMenu(rerooted);
    const existing = byTitle.get(title);
    if (existing !== undefined) {
      // The merge: lowered items keep their place, authored actions follow, separated so the two
      // populations read as the different things they are.
      if (existing.nodes.length > 0 && nodes.length > 0) {
        existing.nodes.push({ kind: 'separator' });
      }
      existing.nodes.push(...nodes);
      continue;
    }
    const bar: BarMenu = { kind: 'menu', id: `menu:${title}`, title, nodes };
    byTitle.set(title, bar);
    entries.push(bar);
  }

  for (const member of buildDirectOrder(direct)) {
    entries.push({ kind: 'action', action: member.action });
  }
  return entries;
}

/** Direct bar actions sort by the same §5 rule, read back out of a one-level menu. */
function buildDirectOrder(direct: readonly ScopedAction[]): ScopedAction[] {
  const order = buildMenu(direct)
    .flatMap((n) => (n.kind === 'item' ? [n.action.id] : []))
    .map((id, i) => [id, i] as const);
  const rank = new Map(order);
  return [...direct].sort((a, b) => (rank.get(a.action.id) ?? 0) - (rank.get(b.action.id) ?? 0));
}
