/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Objects;
import java.util.Optional;

import com.soliscode.webui.common.field.FieldMap;

/**
 * Parameters for a {@link DataSourcePlugin#snapshot} call (plugin-spi.md): the {@code params} that say
 * <em>which data exists</em> (ADR-0035 §1), an optional push-down {@link FilterExpr}, and an upper
 * bound on rows. The filter is applied <em>before</em> {@code maxRows}, so a truncated snapshot still
 * contains only matching rows.
 *
 * <p><strong>The pull path carries params too, and that is the point.</strong> A source that cannot
 * push implements this method and nothing else (ADR-0035 §4) — so if {@code params} were only on
 * {@link SubscriptionRequest}, a scoped pull source could never learn its scope, and would have to
 * smuggle it through {@code filter}, which §1 exists to forbid. The two requests carry the same three
 * things for the same reasons.
 *
 * <p>Params are <strong>untrusted input</strong>; see {@link SubscriptionRequest} for what a plugin
 * owes them.
 *
 * @param params  the declared params for this snapshot's scope; never null, possibly empty
 * @param filter  the predicate to apply, or empty for the whole scope
 * @param maxRows the maximum number of rows to return (must be positive)
 */
public record SnapshotRequest(FieldMap params, Optional<FilterExpr> filter, int maxRows) {

    /**
     * Validates the request; a null {@code filter} is taken as empty.
     *
     * @throws NullPointerException     if {@code params} is null
     * @throws IllegalArgumentException if {@code maxRows} is not positive
     */
    public SnapshotRequest {
        Objects.requireNonNull(params, "params");
        if (filter == null) {
            filter = Optional.empty();
        }
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows must be positive: " + maxRows);
        }
    }

    /**
     * The pre-ADR-0035 shape, kept so every existing caller compiles and behaves identically.
     *
     * @param predicate the predicate to apply, or empty for the whole table
     * @param rowLimit  the maximum number of rows to return
     */
    public SnapshotRequest(final Optional<FilterExpr> predicate, final int rowLimit) {
        this(FieldMap.empty(), predicate, rowLimit);
    }

    /**
     * An unfiltered, unscoped snapshot bounded by {@code maxRows}.
     *
     * @param maxRows the maximum number of rows to return (must be positive)
     * @return a request with empty params and no filter
     * @throws IllegalArgumentException if {@code maxRows} is not positive
     */
    public static SnapshotRequest of(final int maxRows) {
        return new SnapshotRequest(FieldMap.empty(), Optional.empty(), maxRows);
    }

    /**
     * A scoped snapshot bounded by {@code maxRows}.
     *
     * @param params  the declared params for the snapshot's scope
     * @param maxRows the maximum number of rows to return (must be positive)
     * @return an unfiltered request
     * @throws NullPointerException     if {@code params} is null
     * @throws IllegalArgumentException if {@code maxRows} is not positive
     */
    public static SnapshotRequest of(final FieldMap params, final int maxRows) {
        return new SnapshotRequest(params, Optional.empty(), maxRows);
    }
}
