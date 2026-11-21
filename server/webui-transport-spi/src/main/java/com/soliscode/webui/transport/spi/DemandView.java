/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.LinkedHashSet;
import java.util.Set;

/** Adapter-side view of the demanded-table union across all UI servers. */
public interface DemandView {

    /**
     * The demanded table ids across all UI servers.
     *
     * @return the union of every UI server's current demand, as table ids
     */
    Set<String> demandedTables();

    /**
     * The demanded <em>scopes</em> across all UI servers (ADR-0035 §3) — the same union as
     * {@link #demandedTables()}, but carrying the params each demand was made with.
     *
     * <p>The default derives scopes from the table union, which is exactly right for a table that
     * declares no params and <strong>a lie for one that does</strong>: it would hand a source an empty
     * scope nobody asked for, and a source with no directory has nothing to enumerate. So a transport
     * that cannot carry params does not approximate them — it reports the unscoped tables it genuinely
     * knows about, and the caller is responsible for not driving a parameterised table from a demand
     * signal that cannot describe one.
     *
     * <p>Today the in-process transport overrides this; Kafka does not, and until its compacted demand
     * topic carries scope sets a parameterised table is simply not demandable there. That is a real
     * limitation stated out loud, rather than a source quietly serving the wrong thing.
     *
     * @return the union of every UI server's demanded scopes; by default, one unscoped scope per demanded table
     */
    default Set<TableScope> demandedScopes() {
        final Set<TableScope> scopes = new LinkedHashSet<>();
        for (final String tableId : demandedTables()) {
            scopes.add(TableScope.unscoped(tableId));
        }
        return scopes;
    }

    /**
     * Register a best-effort change hint (#45): {@code listener} is invoked when the demanded union MAY have
     * changed, so an adapter that otherwise polls {@link #demandedTables()} can re-read it promptly (e.g. so a
     * republish's new demand takes effect at once rather than on the next poll). The hint is advisory — the
     * listener must re-read {@link #demandedTables()} and tolerate spurious calls (it may fire when the union
     * is unchanged, and a transport may coalesce or drop hints). The default is a no-op — a transport without
     * a push signal relies on the caller's polling. Close the returned handle to unregister.
     *
     * @param listener the hint to run when the demanded union may have changed
     * @return the registration handle; close it to unregister {@code listener}
     */
    default AutoCloseable onChange(final Runnable listener) {
        return () -> {
            // no push signal — the adapter's periodic poll picks up changes
        };
    }
}
