/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * How a source table's rows arrive, read from an ALREADY-VALIDATED document (ADR-0035 §4).
 *
 * <p>The one reconcile-side reading of {@code mode}/{@code refreshMs}, because there were two and
 * they are a drift waiting to happen: the adapter tier decides from this whether to poll a table,
 * and the UI server decides from it whether a scope of that table can report a truncation at all. If
 * those two disagree, a truncating table is classified as ignorable and reports itself whole — the
 * fail-open direction, on the signal whose whole purpose is to say the rows are a prefix.
 *
 * <p><strong>Deliberately NOT version-gated, and deliberately not a second validator.</strong>
 * {@code TableFeed} owns publish: it refuses an unknown {@code mode}, a negative or non-integral
 * {@code refreshMs}, a cadence below the floor, a cadence on a pushing table, and — the one that
 * matters here — it reads {@code mode} as the pushed default when the document predates
 * metadataVersion 1.16. That gate belongs at PUBLISH and nowhere else: a document that reached this
 * class has already been through it, so re-applying the gate here would mean a pre-1.16 document's
 * declared cadence being honoured by one tier and ignored by the other. Everything this reads has
 * already been refused if it was wrong.
 *
 * @param mode      the declared mode, defaulting to {@code subscribe}
 * @param refreshMs the declared cadence in milliseconds; 0 means "no cadence declared"
 */
public record DeclaredFeed(String mode, long refreshMs) {

    /** The default, and what every table was before ADR-0035: the plugin pushes. */
    public static final String MODE_SUBSCRIBE = "subscribe";

    /** The plugin answers {@code snapshot}; the framework re-materialises and diffs. */
    public static final String MODE_SNAPSHOT = "snapshot";

    /**
     * What {@code table} declares — the WHOLE feed, not just the mode.
     *
     * @param table one {@code tables[]} entry
     * @return its {@code mode} (default {@code subscribe}) and {@code refreshMs} (default 0)
     */
    public static DeclaredFeed of(final JsonNode table) {
        return new DeclaredFeed(table.path("mode").asText(MODE_SUBSCRIBE),
                table.path("refreshMs").asLong(0));
    }

    /**
     * Whether the framework re-materialises this table rather than the plugin pushing it.
     *
     * <p>The only question the data-state path asks. A table that is not pull has no materialisation
     * and therefore nothing to say about truncation — which is why it is IGNORABLE in a read set
     * rather than unknown.
     *
     * @return true when the declared mode is {@code snapshot}
     */
    public boolean isPull() {
        return MODE_SNAPSHOT.equals(mode);
    }
}
