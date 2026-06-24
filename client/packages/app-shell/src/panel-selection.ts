/**
 * The per-panel selection contract for panel linking (ADR-0016; components/frontend/panel-linking.md).
 *
 * A view reports **user-initiated** selection via {@link PanelSelection.report} (the emit wiring may
 * broadcast it onto the panel's link channel); a **link-origin** selection is delivered back to the
 * view via {@link PanelSelection.onApply} and must **never re-broadcast** (loop safety). The two host-
 * internal seams — {@link PanelSelection.onReport} (the emit wiring observes user selections) and
 * {@link PanelSelection.applyLink} (the consume wiring pushes a link selection to the view) — are how
 * later slices connect this to the {@link LinkBus} without the view knowing about channels.
 *
 * This is a plain in-window event hub: no connection, no broadcast yet. Slice 5 wires `onReport` →
 * `linkBus.broadcast` and `linkBus.onContext` → `applyLink`.
 */
import type { PanelRow } from '@soliscode/connection';

/** A selection a panel emits or receives (FDC3-bound later): a grid row and/or a chart point. */
export interface SelectionEvent {
  rowKey?: string;
  row?: PanelRow;
  point?: unknown;
  /**
   * A link-origin highlight target by FIELD rather than row key (ADR-0016 consume): select every row
   * whose `field` equals `value`. Lets a table keyed by something other than the linked field (e.g. an
   * order blotter keyed by order id, linked on `symbol`) still follow an incoming context.
   */
  match?: { field: string; value: string };
}

export interface PanelSelection {
  /** The latest selection (user- or link-origin), or undefined if none yet. */
  current(): SelectionEvent | undefined;
  /** View → host: the user selected something (the emit wiring may broadcast it). */
  report(sel: SelectionEvent): void;
  /** Host → view: receive link-origin selections (never re-broadcast). Returns an unsubscribe. */
  onApply(cb: (sel: SelectionEvent) => void): () => void;
  /** Host-internal: observe user-reported selections (the emit wiring subscribes). Returns unsubscribe. */
  onReport(cb: (sel: SelectionEvent) => void): () => void;
  /** Host-internal: push a link-origin selection to the view (fires {@link onApply}). */
  applyLink(sel: SelectionEvent): void;
}

/** Build a fresh per-panel selection hub. */
export function createPanelSelection(): PanelSelection {
  let latest: SelectionEvent | undefined;
  const applyListeners = new Set<(sel: SelectionEvent) => void>();
  const reportListeners = new Set<(sel: SelectionEvent) => void>();
  return {
    current: () => latest,
    report(sel) {
      latest = sel;
      for (const cb of reportListeners) {
        cb(sel);
      }
    },
    onApply(cb) {
      applyListeners.add(cb);
      return () => applyListeners.delete(cb);
    },
    onReport(cb) {
      reportListeners.add(cb);
      return () => reportListeners.delete(cb);
    },
    applyLink(sel) {
      latest = sel;
      for (const cb of applyListeners) {
        cb(sel);
      }
    },
  };
}
