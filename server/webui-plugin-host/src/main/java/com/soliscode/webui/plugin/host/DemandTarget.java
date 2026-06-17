package com.soliscode.webui.plugin.host;

import java.util.Set;
import java.util.function.Supplier;

/**
 * Something the {@link DemandRouter} can reconcile against current bus demand — implemented by
 * {@link SourceRuntime} (which filters to the tables it serves). A seam so the router can be tested
 * against fakes without standing up real sources.
 *
 * <p>The current demand is passed as a {@link Supplier}, not a captured {@code Set}, deliberately: the
 * target reads it <em>inside its own lock</em>, so when several reconcile tasks (or a new-source
 * catch-up) race, whichever acquires the lock last reads the freshest demand and the target converges on
 * the true current value — independent of how the scheduler ordered or overlapped the tasks. Demand is
 * full-set and idempotent, so a redundant reconcile is harmless.
 */
@FunctionalInterface
public interface DemandTarget {

    /** Reconcile to the demand returned by {@code currentDemand}, read under the target's own lock. */
    void reconcileDemand(Supplier<Set<String>> currentDemand);
}
