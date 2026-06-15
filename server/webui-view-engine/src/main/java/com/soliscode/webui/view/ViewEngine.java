package com.soliscode.webui.view;

/**
 * Entry point for materializing tables and creating views (view-engine.md §Public interface). M1.5
 * materializes source tables only; virtual-table DAG compilation and {@code inputClosure} for demand
 * arrive with the Metadata Service.
 */
public final class ViewEngine {

    /** Creates a fresh, empty materialized source table; feed it via {@link MaterializedTable#apply}. */
    public MaterializedTable materialize(final String tableId) {
        return new MaterializedTable(tableId);
    }
}
