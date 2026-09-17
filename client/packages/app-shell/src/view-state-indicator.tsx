/**
 * What a view is showing, as chrome (ADR-0035 §4): a stale/failing source, a refresh in flight, rows
 * that are a truncated prefix of their scope.
 *
 * Sits in the view's own toolbar rather than the panel header, because a panel can hold two views on
 * two tables and a panel-level badge is a claim about whichever one the shell happened to ask. A
 * one-view panel folds its toolbar into the header (#158), so the common case still reads as a panel
 * badge without lying about the uncommon one.
 *
 * Renders nothing at all when everything is fine — chrome that is always present is chrome nobody
 * reads.
 *
 * Both badges are states that HOLD, and that is why they can live here. A `refreshing` indicator was
 * built and removed: on a table with a cadence it appears and disappears every tick, and a badge
 * coming and going in the toolbar reflows the grid under the pointer. Chrome that flickers is worse
 * than chrome that is missing.
 */
import { useSyncExternalStore } from 'react';

import type { ViewStateStore } from './view-state-store.js';

/** Poll-free subscribe: the store notifies, React re-reads. */
function useViewState(store: ViewStateStore): ReturnType<ViewStateStore['state']> {
  return useSyncExternalStore(
    (listener) => store.subscribe(listener),
    () => store.state(),
    () => store.state()
  );
}

export function ViewStateIndicator({
  store,
}: {
  store: ViewStateStore;
}): React.ReactElement | null {
  const state = useViewState(store);
  const badges: React.ReactElement[] = [];
  if (state.health !== 'live') {
    // The SOURCE is degraded. Deliberately not merged with `incomplete` below: one says the data
    // may be out of date, the other says there is more of it than you are being shown, and a user
    // who reads "partial" as "stale" scrolls looking for rows that are not missing.
    badges.push(
      <span
        key="health"
        className="sc-view-state sc-view-state-health"
        data-health={state.health}
        title={
          state.health === 'error'
            ? 'This table’s source is failing; the rows shown may be out of date.'
            : 'This table’s source is lagging; the rows shown may be out of date.'
        }
      >
        {state.health === 'error' ? 'Source error' : 'Stale'}
      </span>
    );
  }
  if (state.incomplete) {
    badges.push(
      <span
        key="incomplete"
        className="sc-view-state sc-view-state-incomplete"
        title="Showing part of this data: the source returned more rows than the limit allows."
      >
        Partial
      </span>
    );
  }
  if (badges.length === 0) {
    return null;
  }
  return (
    <span className="sc-view-state-group" data-testid="view-state">
      {badges}
    </span>
  );
}
