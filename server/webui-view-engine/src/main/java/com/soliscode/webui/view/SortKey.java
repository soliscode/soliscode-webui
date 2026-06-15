package com.soliscode.webui.view;

import java.util.Objects;

/**
 * One column of a view's server-side sort (view-engine.md §ViewInstance). The view orders rows by
 * the sort-key list, breaking ties by record key for a stable, deterministic order.
 */
public record SortKey(String column, Direction direction) {

    /** Sort direction for a {@link SortKey}. */
    public enum Direction { ASC, DESC }

    public SortKey {
        Objects.requireNonNull(column, "column");
        Objects.requireNonNull(direction, "direction");
    }

    public static SortKey asc(final String column) {
        return new SortKey(column, Direction.ASC);
    }

    public static SortKey desc(final String column) {
        return new SortKey(column, Direction.DESC);
    }
}
