/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.LinkedHashSet;
import java.util.Set;

/** UI-server-side demand signaling: declares the demanded table set (idempotent, full-set). */
public interface DemandPublisher extends AutoCloseable {

    /**
     * Declare the demanded tables: the full set, replacing everything this UI server previously demanded.
     *
     * @param tableIds every table this UI server currently demands
     */
    void demand(Set<String> tableIds);

    /**
     * Declare demand as {@linkplain TableScope scopes} rather than bare table ids (ADR-0035 §3).
     *
     * <p>Full-set and idempotent, exactly like {@link #demand}: this replaces everything this UI server
     * previously demanded, so a scope nobody is viewing any more simply stops being named — which is
     * how a scope is released, and therefore how its rows become evictable.
     *
     * <p>The default drops the params and declares the table ids, which is correct for a transport that
     * cannot carry a scope and wrong to rely on for a table that declares params — see
     * {@link DemandView#demandedScopes()} for why that asymmetry is deliberate rather than an omission.
     *
     * @param scopes every scope this UI server currently demands
     */
    default void demandScopes(final Set<TableScope> scopes) {
        final Set<String> tableIds = new LinkedHashSet<>();
        for (final TableScope scope : scopes) {
            tableIds.add(scope.tableId());
        }
        demand(tableIds);
    }

    @Override
    void close();
}
