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
  // Retain the latest overlay (a BehaviorSubject) and replay it to a late subscriber (#77). A table view
  // registers `onApplyFilter` only inside `channel.onSubscribed`, but the coordinator can push a channel's
  // RETAINED context before that (workspace restore rejoins channels after `controller.restore`); without
  // retention that context is lost and the table comes up missing the link filter its channel-mates have.
  // Retaining at this shared boundary covers table, chart, and any future overlay consumer. `hasLast`
  // distinguishes "never applied" (replay nothing) from an explicit retained `null`-clear (replay it — a
  // harmless no-op for a fresh consumer).
  let last: GridFilterClause[] | null = null;
  let hasLast = false;
  return {
    applyFilter: (clauses) => {
      last = clauses;
      hasLast = true;
      for (const cb of listeners) {
        cb(clauses);
      }
    },
    onApplyFilter: (cb) => {
      listeners.add(cb);
      if (hasLast) {
        cb(last); // replay the retained overlay so a subscriber registering after the push still gets it
      }
      return () => listeners.delete(cb);
    },
  };
}
