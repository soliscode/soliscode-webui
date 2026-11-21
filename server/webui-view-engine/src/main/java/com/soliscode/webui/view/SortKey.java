/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import java.util.Objects;

/**
 * One column of a view's server-side sort (view-engine.md §ViewInstance). The view orders rows by
 * the sort-key list, breaking ties by record key for a stable, deterministic order.
 *
 * @param column the id of the column to sort by
 * @param direction whether the column sorts ascending or descending
 */
public record SortKey(String column, Direction direction) {

    /** Sort direction for a {@link SortKey}. */
    public enum Direction {
        /** Ascending: smallest value first, in {@link FieldValues#compare} order. */
        ASC,
        /** Descending: the reverse of {@link FieldValues#compare} order, so largest value first and null last. */
        DESC
    }

    /**
     * Rejects a {@code null} component.
     *
     * @param column the id of the column to sort by
     * @param direction the sort direction
     * @throws NullPointerException if either component is {@code null}
     */
    public SortKey {
        Objects.requireNonNull(column, "column");
        Objects.requireNonNull(direction, "direction");
    }

    /**
     * An ascending sort on one column.
     *
     * @param column the id of the column to sort by
     * @return a sort key with {@link Direction#ASC}
     */
    public static SortKey asc(final String column) {
        return new SortKey(column, Direction.ASC);
    }

    /**
     * A descending sort on one column.
     *
     * @param column the id of the column to sort by
     * @return a sort key with {@link Direction#DESC}
     */
    public static SortKey desc(final String column) {
        return new SortKey(column, Direction.DESC);
    }
}
