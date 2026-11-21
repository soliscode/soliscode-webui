/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.LinkedHashMap;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.field.ScopeValues;
import com.soliscode.webui.view.RowFilter;

/**
 * The MEMBERSHIP half of a scope (ADR-0035 §3).
 *
 * <p>A param does two things, and they are easy to confuse: it reaches the source as a contract
 * about which data should exist, and it ALSO becomes a predicate here. It has to, because every
 * scope of a table shares ONE {@code MaterializedTable} — demand is not membership — so without
 * this a subscription to {@code /home} sees the rows another subscription pulled in for
 * {@code /etc}. This is not the push-down §1 rejects: the param still travels to the source.
 */
final class ScopePredicate {

    private ScopePredicate() {
    }

    /**
     * The user filter ANDed with the scope's membership predicate.
     *
     * @param handle the table the scope's columns resolve against, or null when it is gone: a
     *               non-empty scope then throws rather than degrade to no predicate
     */
    static RowFilter and(final RowFilter userFilter, final FieldMap scope,
            final MarketDataBackend.@Nullable TableHandle handle, final Map<String, FieldType> fieldTypes) {
        if (scope.size() == 0) {
            return userFilter;
        }
        if (handle == null) {
            // A held scope with nothing to resolve it against must never degrade to "no predicate":
            // that is the fail-OPEN direction, and it un-scopes a live subscription silently.
            throw new IllegalStateException("cannot apply a scope without its table handle");
        }
        final Map<String, Object> byColumn = byColumn(scope, handle, fieldTypes);
        if (byColumn.isEmpty()) {
            return userFilter;
        }
        final RowFilter membership = (key, row) -> {
            for (final Map.Entry<String, Object> entry : byColumn.entrySet()) {
                // ScopeValues, not Objects.equals: a scope's decimal is canonical and a row's keeps
                // the source's scale, so #186 lives in this comparison and not in either value.
                if (!ScopeValues.matches(row.get(entry.getKey()), entry.getValue())) {
                    return false;
                }
            }
            return true;
        };
        return (key, row) -> userFilter.test(key, row) && membership.test(key, row);
    }

    /** The scope's values keyed by the COLUMN each param names, for the columns the table has. */
    private static Map<String, Object> byColumn(final FieldMap scope, final MarketDataBackend.TableHandle handle,
            final Map<String, FieldType> fieldTypes) {
        final Map<String, String> columnById = new LinkedHashMap<>();
        for (final ScopeParam param : handle.params()) {
            columnById.put(param.id(), param.column());
        }
        final Map<String, Object> byColumn = new LinkedHashMap<>();
        for (final String id : scope.columns()) {
            final String column = columnById.getOrDefault(id, id);
            if (fieldTypes.containsKey(column)) {
                byColumn.put(column, scope.get(id));
            }
        }
        return byColumn;
    }
}
