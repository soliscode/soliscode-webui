/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view.vtable;

/**
 * Incremental aggregate functions (doc 06 §Virtual table model), in two families.
 *
 * <p><b>Additive</b> — {@link #SUM}, {@link #COUNT}, {@link #AVG} — are maintainable from a running
 * total plus a member count, with no per-value index, and compute a NEW number in a declared
 * numeric carrier.
 *
 * <p><b>Indexed</b> — {@link #LAST}, {@link #MIN}, {@link #MAX} (#135) — return a value that already
 * exists in a row, so they emit it unchanged (any carrier type, not only numeric) and each keeps a
 * per-group ordered index: when the row holding the answer leaves or changes, the answer must come
 * from the remaining members. See view-engine.md §Indexed aggregates.
 */
public enum AggregateFn {
    /** Additive: the running total of the group's non-null {@code of} values. */
    SUM,
    /** Additive: the number of rows in the group (reads no input column). */
    COUNT,
    /** Additive: the mean of the group's non-null {@code of} values; omitted when every value is null. */
    AVG,
    /**
     * Indexed: the {@code of} value of the group's row with the greatest {@code by} value, or of its
     * most recently updated row when there is no {@code by}.
     */
    LAST,
    /** Indexed: the least {@code of} value in the group. */
    MIN,
    /** Indexed: the greatest {@code of} value in the group. */
    MAX;

    /**
     * True for the functions that keep a per-group ordered index and pass their value through.
     *
     * @return {@code true} for {@link #LAST}, {@link #MIN} and {@link #MAX}; {@code false} for the additive ones
     */
    public boolean isIndexed() {
        return this == LAST || this == MIN || this == MAX;
    }
}
