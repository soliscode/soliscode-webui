/**
 * The RENDER-time half of the pin model (ADR-0029 §6): which of a toolbar surface's members the user
 * has pinned to its inline strip, and in what order.
 *
 * This is deliberately a different predicate from `pin-policy`'s write-time `pinnableHere`, and the two
 * are kept apart by name because conflating them loses data rather than tidiness. Here the question is
 * instance-aware — "does this entry name an action THIS surface shows?" — and an entry that does not is
 * **skipped**, never removed: `panel.prices`'s toolbar must not delete a `panel.blotter` entry from an
 * app-wide list merely because it does not resolve here.
 */
import { ACTION_PIN_PREFIX } from './interpreter.js';
import { capSurface } from './pin-policy.js';
import type { ScopedAction, ToolbarSlot } from './action-placement.js';

/**
 * Split a surface's members into the pinned inline strip and the overflow menu.
 *
 * Matching is by **exact scope-qualified id**. Resolving a pin through a surface's bare-id map instead
 * would let an entry naming a panel action silently bind to a nearer view action of the same name —
 * a pinned button that invokes a different command, which is the one outcome worse than a pin that
 * does not render.
 */
export function splitByPins(
  members: ScopedAction[],
  pins: readonly string[]
): { inline: ScopedAction[]; overflow: ScopedAction[] } {
  const byScopedId = new Map<string, ScopedAction>();
  for (const member of members) {
    const scopedId = member.action.scopedId;
    if (scopedId !== undefined) {
      byScopedId.set(`${ACTION_PIN_PREFIX}${scopedId}`, member);
    }
  }
  const inline: ScopedAction[] = [];
  const pinned = new Set<ScopedAction>();
  for (const entry of pins) {
    const member = byScopedId.get(entry);
    if (member !== undefined && !pinned.has(member)) {
      pinned.add(member);
      inline.push(member);
    }
  }
  // The cap belongs to the SURFACE, not the stored list: the list is an app-wide union across every
  // panel and view, and capping it would drop entries that render somewhere else entirely.
  const capped = capSurface(inline);
  const shown = new Set(capped);
  return {
    inline: capped,
    overflow: members.filter((member) => !shown.has(member)),
  };
}

/** A surface member that survived `toolbarSlot` and its visibility guard. */
export interface ToolbarMember {
  scoped: ScopedAction;
  enabled: boolean;
  slot: ToolbarSlot;
}

/**
 * The whole inline/overflow decision for one toolbar surface, under BOTH regimes — shared so the panel
 * header and the view toolbar cannot drift, which is the same reason `toolbarSlot` is shared.
 *
 * At =<1.8 the split is the declared one (`primary` / `placement: "toolbar"` inline, the rest overflow).
 * At 1.9 every member's default home is the overflow and the user's pin list promotes, in pin order.
 * The overflow itself survives this slice on purpose: it is the own-scope default home, and slice 3 —
 * which builds the per-surface menus that replace it — is what retires it. Deleting it here would have
 * stranded every own-scope action that declared no `toolbars` entry.
 */
export function splitToolbar(
  members: ToolbarMember[],
  pins: readonly string[]
): { inline: ToolbarMember[]; overflow: ToolbarMember[] } {
  const promoted = splitByPins(
    members.map((m) => m.scoped),
    pins
  ).inline;
  const byScoped = new Map(members.map((m) => [m.scoped, m]));
  const inline: ToolbarMember[] = [];
  const taken = new Set<ToolbarMember>();
  for (const scoped of promoted) {
    const member = byScoped.get(scoped);
    if (member !== undefined) {
      inline.push(member);
      taken.add(member);
    }
  }
  const overflow: ToolbarMember[] = [];
  for (const member of members) {
    if (taken.has(member)) {
      continue;
    }
    if (member.slot === 'inline') {
      inline.push(member); // the =<1.8 declared promotion
    } else {
      overflow.push(member);
    }
  }
  return { inline, overflow };
}
