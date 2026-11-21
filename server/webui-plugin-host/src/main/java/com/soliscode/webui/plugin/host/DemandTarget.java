/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.plugin.host;

import java.util.Set;
import java.util.function.Supplier;

import com.soliscode.webui.transport.spi.TableScope;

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

    /**
     * Reconcile to the demand returned by {@code currentDemand}, read under the target's own lock.
     *
     * <p>Since ADR-0035 the unit is a {@link TableScope} — a table id plus the params it was demanded
     * with — because a table can be demanded at two scopes at once and a bare id cannot say which.
     *
     * @param currentDemand supplies the full set of scopes demanded on the bus right now; called under the
     *                      target's lock, so the freshest read wins
     */
    void reconcileDemand(Supplier<Set<TableScope>> currentDemand);
}
