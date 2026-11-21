/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.spi;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * One demanded <em>scope</em> of a table: its id, plus the params that say which data exists
 * (ADR-0035 §1, §3).
 *
 * <p>Demand used to be a table id and nothing else, which is why a parameterised source could be
 * declared and never driven — there was nowhere for a scope to ride. A scope is the unit a source is
 * subscribed at: two viewers on two directories are two scopes of one table, live at once.
 *
 * <p><strong>A scope is a value, and its identity is the whole tuple.</strong> {@link FieldMap} is
 * compared by content, so two scopes with equal params are the same demand however many viewers
 * produced them — which is what makes a full-set demand union idempotent, the property every caller
 * of {@link DemandView} already relies on.
 *
 * @param tableId the table being demanded
 * @param params  the scope's params; empty for a table that declares none
 */
public record TableScope(String tableId, FieldMap params) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException     if {@code tableId} or {@code params} is {@code null}
     * @throws IllegalArgumentException if {@code tableId} is blank
     */
    public TableScope {
        Objects.requireNonNull(tableId, "tableId");
        Objects.requireNonNull(params, "params");
        if (tableId.isBlank()) {
            throw new IllegalArgumentException("tableId must not be blank");
        }
    }

    /**
     * The whole of a table that declares no params — what every demand was before ADR-0035.
     *
     * @param tableId the table being demanded
     * @return a scope of {@code tableId} with empty params
     * @throws NullPointerException     if {@code tableId} is {@code null}
     * @throws IllegalArgumentException if {@code tableId} is blank
     */
    public static TableScope unscoped(final String tableId) {
        return new TableScope(tableId, FieldMap.empty());
    }

    /**
     * Whether this scope carries no params at all.
     *
     * @return {@code true} if {@code params} is empty
     */
    public boolean isUnscoped() {
        return params.size() == 0;
    }
}
