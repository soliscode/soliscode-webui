/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.datasource.spi;

import java.util.Objects;

import com.soliscode.webui.common.field.FieldMap;

/**
 * Parameters for a {@link DataSourcePlugin#query} call (plugin-spi.md): the metadata-defined query to run,
 * its bound parameters, and the page size the cursor should return at most per page.
 *
 * @param queryRef the metadata query id this invocation runs
 * @param params   the bound query parameters (already schema-validated by the host)
 * @param pageSize the maximum rows per {@link QueryCursor#nextPage()} (must be positive)
 */
public record QuerySpec(String queryRef, FieldMap params, int pageSize) {

    /**
     * Validates the spec.
     *
     * @throws NullPointerException     if {@code queryRef} or {@code params} is null
     * @throws IllegalArgumentException if {@code queryRef} is blank or {@code pageSize} is not positive
     */
    public QuerySpec {
        Objects.requireNonNull(queryRef, "queryRef");
        Objects.requireNonNull(params, "params");
        if (queryRef.isBlank()) {
            throw new IllegalArgumentException("queryRef must not be blank");
        }
        if (pageSize <= 0) {
            throw new IllegalArgumentException("pageSize must be positive: " + pageSize);
        }
    }
}
