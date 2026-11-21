/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

/**
 * Entry point for materializing tables and creating views (view-engine.md §Public interface). M1.5
 * materializes source tables only; virtual-table DAG compilation and {@code inputClosure} for demand
 * arrive with the Metadata Service.
 */
public final class ViewEngine {

    /** Creates a view engine; it holds no state. */
    public ViewEngine() {
    }

    /**
     * Creates a fresh, empty materialized source table; feed it via {@link MaterializedTable#apply}.
     *
     * @param tableId the id of the source table, as named in the metadata
     * @return a new table with no rows; each call returns a new instance
     */
    public MaterializedTable materialize(final String tableId) {
        return new MaterializedTable(tableId);
    }
}
