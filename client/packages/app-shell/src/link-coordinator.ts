/**
 * Panel-linking runtime wiring (ADR-0016): bridges a view's {@link PanelSelection} to the worker
 * {@link LinkBus} per a view's metadata `linking` block.
 *
 * - **Emit**: a user selection a view `report`s is turned into an FDC3 {@link Context} from the emit
 *   field map (context-path ← column) and broadcast on the panel's channel. Gated on membership: an
 *   unlinked panel broadcasts nothing (and records no metric).
 * - **Consume**: a context arriving on the panel's channel is matched against the view's consume rules
 *   by `type`. The **highlight** reaction maps it to a field match (column ← context value) and pushes
 *   it to the view via {@link PanelSelection.applyLink} (scroll-to + select every matching row, never
 *   re-broadcast). The **filter** and
 *   **resubscribe** reactions both map it to link filter clauses pushed via
 *   {@link PanelLinkOverlay.applyFilter}, cleared on unlink/switch; the view interprets the overlay (a
 *   table ANDs it onto the user filter, a chart re-subscribes scoped to it). Field maps are
 *   column ← context-path for consume.
 *
 * One {@link LinkCoordinator} per panel owns the single `linkBus.onContext(panelId)` registration and
 * fans each context (and clear-on-unlink) to the panel's per-view consumers (origin exclusion is
 * handled by the bus).
 */
import type { GridFilterClause } from '@soliscode/components';
import type { ConnectionClient, Context, PanelRow } from '@soliscode/connection';
import { CHANNEL_NONE, type LinkMembership } from '@soliscode/layout';

import type { ConsumeRule, EmitRule, LinkBinding } from './interpreter.js';
import type { PanelLinkOverlay } from './panel-link-overlay.js';
import type { PanelSelection, SelectionEvent } from './panel-selection.js';

/** A per-view consume handler: react to incoming context, and clear standing overlays on unlink/switch. */
interface LinkConsumer {
  onContext(context: Context): void;
  onClear(): void;
}

export interface LinkCoordinator {
  /** Broadcast a context on the panel's channel; no-op (no wire traffic) when the panel is unlinked. */
  emit(context: Context): void;
  /** Register a per-view consumer; the coordinator fans each incoming context (and clears) to all. */
  registerConsumer(consumer: LinkConsumer): () => void;
  /** Drop the bus subscription + membership subscription + all consumers (panel close). */
  dispose(): void;
}

/**
 * Build a per-panel coordinator over the worker link bus. `membership` gates emit (an unlinked panel
 * broadcasts nothing — no chatter) and drives clear-on-unlink: when the panel leaves its channel (to
 * none or another), every consumer's standing overlay is cleared (the new channel's retained context
 * then re-applies on join).
 */
export function createLinkCoordinator(
  connection: ConnectionClient,
  panelId: string,
  membership: LinkMembership
): LinkCoordinator {
  const consumers = new Set<LinkConsumer>();
  const offContext = connection.linkBus.onContext(panelId, (context) => {
    for (const consumer of consumers) {
      consumer.onContext(context);
    }
  });
  const offMembership = membership.subscribe((changedPanelId) => {
    if (changedPanelId === panelId) {
      for (const consumer of consumers) {
        consumer.onClear();
      }
    }
  });
  return {
    emit: (context) => {
      const channel = membership.get(panelId);
      if (channel === CHANNEL_NONE) {
        // Unlinked: don't broadcast. The bus would drop it anyway — now because CHANNEL_NONE is
        // refused as a channel ARGUMENT rather than because the panel resolves to no membership —
        // but not sending it keeps the chatter off the wire.
        return;
      }
      // The emitter names its own channel (ADR-0031). Today that is the colour the panel is on, which
      // is also the one it listens to; from slice 3 it is the panel's OWN channel, which it is not a
      // member of — so the caller has to say, and the bus can no longer infer it from membership.
      connection.linkBus.broadcast(panelId, channel, context);
      connection.recordMetric('client.link.broadcasts', 1);
    },
    registerConsumer: (consumer) => {
      consumers.add(consumer);
      return () => consumers.delete(consumer);
    },
    dispose: () => {
      offContext();
      offMembership();
      consumers.clear();
    },
  };
}

/**
 * Wire one view's emit/consume bindings to the panel coordinator via its selection hub + link overlay.
 * Returns a disposer; no-op when the view declares no linking. Handles all MVP consume reactions:
 * `highlight` (→ {@link PanelSelection.applyLink}) and `filter`/`resubscribe` (→
 * {@link PanelLinkOverlay.applyFilter}, the view interpreting the overlay).
 */
export function wireViewLinking(
  binding: LinkBinding | undefined,
  selection: PanelSelection,
  overlay: PanelLinkOverlay,
  coordinator: LinkCoordinator
): () => void {
  if (!binding) {
    return () => undefined;
  }
  const offs: Array<() => void> = [];
  if (binding.emits.length > 0) {
    offs.push(
      selection.onReport((sel) => {
        if (!sel.row) {
          return; // a point/keyless selection can't be mapped to context fields yet
        }
        for (const emit of binding.emits) {
          coordinator.emit(buildContext(emit, sel.row));
        }
      })
    );
  }
  // `filter` and `resubscribe` both push a link filter overlay; the *view* interprets it — a table ANDs
  // it onto the user filter (filter), a chart re-subscribes scoped to it (resubscribe).
  const isOverlay = (reaction: string): boolean =>
    reaction === 'filter' || reaction === 'resubscribe';
  const hasReaction = binding.consumes.some(
    (rule) => rule.reaction === 'highlight' || isOverlay(rule.reaction)
  );
  if (hasReaction) {
    const clearsOverlay = binding.consumes.some((rule) => isOverlay(rule.reaction));
    offs.push(
      coordinator.registerConsumer({
        onContext: (context) => {
          for (const consume of binding.consumes) {
            if (consume.type !== context.type) {
              continue;
            }
            if (consume.reaction === 'highlight') {
              const sel = contextToHighlight(consume, context);
              if (sel) {
                selection.applyLink(sel);
              }
            } else if (isOverlay(consume.reaction)) {
              // MVP: the overlay holds one filter clause set, so each context REPLACES the prior (the
              // instrument-follow case). A view consuming two overlay *types* keeps only the last to
              // arrive — fine for now; compose-by-type is a later refinement if needed.
              overlay.applyFilter(contextToFilter(consume, context));
            }
          }
        },
        // On unlink/switch, clear the standing overlay (highlight has no standing state).
        onClear: () => {
          if (clearsOverlay) {
            overlay.applyFilter(null);
          }
        },
      })
    );
  }
  return () => {
    for (const dispose of offs) {
      dispose();
    }
  };
}

/** Coerce a grid cell to a context string; bytes have no context representation (skip). */
function fieldToString(value: PanelRow['fields'][string] | undefined): string | undefined {
  if (typeof value === 'string') {
    return value;
  }
  if (typeof value === 'number' || typeof value === 'boolean') {
    return String(value);
  }
  return undefined;
}

/** Build an FDC3 Context from an emit rule + the selected row (context-path ← column). */
function buildContext(emit: EmitRule, row: PanelRow): Context {
  const context: Context = { type: emit.type };
  for (const [contextPath, column] of Object.entries(emit.fields)) {
    const value = fieldToString(row.fields[column]);
    if (value !== undefined) {
      setPath(context, contextPath, value);
    }
  }
  return context;
}

/**
 * The highlight target from a consume rule + context. The consume field map is column ← context-path;
 * the highlight reaction selects every row whose mapped **column** equals the (first) mapped context
 * value — a field match, not a row-key match. When that column is the table's key (the canonical
 * `symbol` case) this picks the one keyed row; when it isn't (an order blotter keyed by order id,
 * linked on `symbol`) it picks every matching row, so a hierarchy table can still follow a context.
 */
function contextToHighlight(consume: ConsumeRule, context: Context): SelectionEvent | undefined {
  for (const [column, contextPath] of Object.entries(consume.fields)) {
    const value = getPath(context, contextPath);
    if (typeof value === 'string') {
      return { match: { field: column, value } };
    }
  }
  return undefined;
}

/**
 * Build the link filter clauses from a consume rule + context (consume field map: column ← context-path).
 * Each mapped column becomes an equality clause `column = <context value>`; the table view ANDs these
 * onto the user's own filter. A field whose context value is missing/non-string is skipped.
 */
function contextToFilter(consume: ConsumeRule, context: Context): GridFilterClause[] {
  const clauses: GridFilterClause[] = [];
  for (const [column, contextPath] of Object.entries(consume.fields)) {
    const value = getPath(context, contextPath);
    if (typeof value === 'string') {
      clauses.push({ column, op: 'eq', values: [value] });
    }
  }
  return clauses;
}

/** Set a dotted path on a plain object, creating intermediate objects (e.g. `id.ticker`). */
function setPath(target: Record<string, unknown>, path: string, value: string): void {
  const parts = path.split('.').filter((part) => part !== '');
  if (parts.length === 0) {
    return;
  }
  let node = target;
  for (let i = 0; i < parts.length - 1; i++) {
    const key = parts[i];
    if (key === undefined) {
      continue;
    }
    const next = node[key];
    if (typeof next === 'object' && next !== null) {
      node = next as Record<string, unknown>;
    } else {
      const created: Record<string, unknown> = {};
      node[key] = created;
      node = created;
    }
  }
  const last = parts[parts.length - 1];
  if (last !== undefined) {
    node[last] = value;
  }
}

/** Read a dotted path from a plain object, or undefined if any segment is missing. */
function getPath(source: Record<string, unknown>, path: string): unknown {
  let node: unknown = source;
  for (const part of path.split('.')) {
    if (typeof node !== 'object' || node === null) {
      return undefined;
    }
    node = (node as Record<string, unknown>)[part];
  }
  return node;
}
