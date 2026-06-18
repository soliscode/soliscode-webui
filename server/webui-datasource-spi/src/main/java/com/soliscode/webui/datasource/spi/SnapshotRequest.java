package com.soliscode.webui.datasource.spi;

import java.util.Optional;

/**
 * Parameters for a {@link DataSourcePlugin#snapshot} call (plugin-spi.md): an optional push-down
 * {@link FilterExpr} and an upper bound on rows. The filter is applied <em>before</em> {@code maxRows},
 * so a truncated snapshot still contains only matching rows.
 *
 * @param filter  the predicate to apply, or empty for the whole table
 * @param maxRows the maximum number of rows to return (must be positive)
 */
public record SnapshotRequest(Optional<FilterExpr> filter, int maxRows) {

    public SnapshotRequest {
        if (filter == null) {
            filter = Optional.empty();
        }
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be positive: " + maxRows);
        }
    }

    /** An unfiltered snapshot bounded by {@code maxRows}. */
    public static SnapshotRequest of(final int maxRows) {
        return new SnapshotRequest(Optional.empty(), maxRows);
    }
}
