/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.view;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.record.RecordKey;

/**
 * The client membership predicate for a view (view-engine.md §Membership). M1.5 takes a plain Java
 * predicate; the CEL-compiled, capped filter and the entitlement hook arrive in a later phase.
 */
@FunctionalInterface
public interface RowFilter {

    /**
     * Whether the row belongs to the view.
     *
     * @param key the row's record key
     * @param row the row's current field values
     * @return {@code true} to admit the row into the view's membership
     */
    boolean test(RecordKey key, FieldMap row);

    /**
     * A filter that admits every row.
     *
     * @return a filter whose {@link #test} is always {@code true}
     */
    static RowFilter all() {
        return (key, row) -> true;
    }
}
