/**
 * A view's **link-overlay** sink (ADR-0016 consume reactions beyond `highlight`): the host pushes a
 * non-persistent link filter overlay — or null to clear it (on unlink / channel switch). The link
 * filter is never written into the panel's persisted view state. Mirrors {@link PanelSelection}: the
 * view subscribes via {@link onApplyFilter}; the link coordinator pushes via {@link applyFilter}.
 *
 * Both consume reactions that scope a subscription ride this one overlay; the **view** interprets it: a
 * table ANDs the clauses onto its user filter (`filter` reaction), a chart re-subscribes scoped to them
 * (`resubscribe` reaction, realized as a membership-scoping `SUBSCRIBE_UPDATE`).
 */
import type { GridFilterClause } from '@soliscode/components';

export interface PanelLinkOverlay {
  /** Host → view: apply the link filter (ANDed with the user filter), or null to clear it. */
  applyFilter(clauses: GridFilterClause[] | null): void;
  /** View ← host: receive link filter overlays. Returns an unsubscribe. */
  onApplyFilter(cb: (clauses: GridFilterClause[] | null) => void): () => void;
}

export function createPanelLinkOverlay(): PanelLinkOverlay {
  const listeners = new Set<(clauses: GridFilterClause[] | null) => void>();
  return {
    applyFilter: (clauses) => {
      for (const cb of listeners) {
        cb(clauses);
      }
    },
    onApplyFilter: (cb) => {
      listeners.add(cb);
      return () => listeners.delete(cb);
    },
  };
}
