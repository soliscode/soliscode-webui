/**
 * Panel-linking runtime wiring (ADR-0016): bridges a view's {@link PanelSelection} to the worker
 * {@link LinkBus} per a view's metadata `linking` block.
 *
 * - **Emit**: a user selection a view `report`s is turned into an FDC3 {@link Context} from the emit
 *   field map (context-path ← column) and broadcast on the panel's channel. An unlinked panel's
 *   broadcast is a no-op (the bus drops it), so emit can fire unconditionally.
 * - **Consume**: a context arriving on the panel's channel is matched against the view's consume rules
 *   by `type`; the **highlight** reaction maps it back to a row key (consume field map: column ←
 *   context-path) and pushes it to the view via {@link PanelSelection.applyLink} (scroll-to + select,
 *   never re-broadcast). `filter`/`resubscribe` reactions land in a later slice.
 *
 * One {@link LinkCoordinator} per panel owns the single `linkBus.onContext(panelId)` registration and
 * fans each context to the panel's per-view consumers (origin exclusion is handled by the bus).
 */
import type { ConnectionClient, Context, PanelRow } from '@soliscode/connection';

import type { ConsumeRule, EmitRule, LinkBinding } from './interpreter.js';
import type { PanelSelection, SelectionEvent } from './panel-selection.js';

export interface LinkCoordinator {
  /** Broadcast a context on the panel's channel (no-op when the panel is unlinked). */
  emit(context: Context): void;
  /** Register a per-view consume handler; the coordinator fans each incoming context to all of them. */
  registerConsumer(handler: (context: Context) => void): () => void;
  /** Drop the bus subscription + all consumers (panel close). */
  dispose(): void;
}

/** Build a per-panel coordinator over the worker link bus. */
export function createLinkCoordinator(
  connection: ConnectionClient,
  panelId: string
): LinkCoordinator {
  const consumers = new Set<(context: Context) => void>();
  const off = connection.linkBus.onContext(panelId, (context) => {
    for (const handler of consumers) {
      handler(context);
    }
  });
  return {
    emit: (context) => {
      connection.linkBus.broadcast(panelId, context);
    },
    registerConsumer: (handler) => {
      consumers.add(handler);
      return () => consumers.delete(handler);
    },
    dispose: () => {
      off();
      consumers.clear();
    },
  };
}

/**
 * Wire one view's emit/consume bindings to the panel coordinator via its selection hub. Returns a
 * disposer. No-op when the view declares no linking. (MVP: the `highlight` consume reaction only;
 * `filter`/`resubscribe` are added with the data-layer overlay in a later slice.)
 */
export function wireViewLinking(
  binding: LinkBinding | undefined,
  selection: PanelSelection,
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
  if (binding.consumes.some((rule) => rule.reaction === 'highlight')) {
    offs.push(
      coordinator.registerConsumer((context) => {
        for (const consume of binding.consumes) {
          if (consume.reaction !== 'highlight' || consume.type !== context.type) {
            continue;
          }
          const sel = contextToHighlight(consume, context);
          if (sel) {
            selection.applyLink(sel);
          }
        }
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
 * The highlight target row key from a consume rule + context. The consume field map is column ←
 * context-path; the MVP highlight reaction selects the row whose key equals the (first) mapped context
 * value (the canonical case: the consume column is the table's key, e.g. `symbol`).
 */
function contextToHighlight(consume: ConsumeRule, context: Context): SelectionEvent | undefined {
  for (const contextPath of Object.values(consume.fields)) {
    const value = getPath(context, contextPath);
    if (typeof value === 'string') {
      return { rowKey: value };
    }
  }
  return undefined;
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
