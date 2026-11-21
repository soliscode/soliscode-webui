/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.common.field.FieldMap;
import com.soliscode.webui.common.field.FieldType;
import com.soliscode.webui.common.record.RecordKey;
import com.soliscode.webui.view.MaterializedTable;
import com.soliscode.webui.view.RowFilter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The membership half of a scope, ANDed onto the user's filter (ADR-0035 §3), on its own: the socket
 * tests reach it only through a subscription whose scope resolves against a live handle.
 */
class ScopePredicateTest {

    private static final RecordKey KEY = RecordKey.of("k");
    private static final Map<String, FieldType> TYPES = Map.of("dir", FieldType.STRING, "size", FieldType.INT64);
    /** Param {@code folder} narrows on column {@code dir}: the id and the column differ on purpose. */
    private static final MarketDataBackend.TableHandle HANDLE = new MarketDataBackend.TableHandle(
            new MaterializedTable("files"), List.of(),
            List.of(new ScopeParam("folder", "dir", "string", true, "client", List.of(), null, null)));

    private static FieldMap row(final String dir, final long size) {
        return FieldMap.builder().put("dir", dir).put("size", size).build();
    }

    @Test
    void anEmptyScopeLeavesTheUserFilterAsItIs() {
        final RowFilter user = (key, row) -> false;
        assertSame(user, ScopePredicate.and(user, FieldMap.empty(), null, TYPES));
    }

    /** The fail-OPEN direction: a held scope with no handle must refuse, never serve unscoped. */
    @Test
    void aScopeWithNoHandleIsRefusedRatherThanDropped() {
        final FieldMap scope = FieldMap.builder().put("folder", "/home").build();
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ScopePredicate.and(RowFilter.all(), scope, null, TYPES));
        assertEquals("cannot apply a scope without its table handle", e.getMessage());
    }

    /** A scope whose params name no column of the schema has nothing to narrow on. */
    @Test
    void aScopeOnNoKnownColumnLeavesTheUserFilterAsItIs() {
        final RowFilter user = (key, row) -> true;
        final FieldMap scope = FieldMap.builder().put("elsewhere", "x").build();
        assertSame(user, ScopePredicate.and(user, scope, HANDLE, TYPES));
    }

    /** Keyed by param id on the way in and by COLUMN on the way out, and ANDed: both halves must hold. */
    @Test
    void aRowMustPassTheUserFilterAndBeInTheScope() {
        final FieldMap scope = FieldMap.builder().put("folder", "/home").build();
        final RowFilter scoped = ScopePredicate.and((key, row) -> (Long) row.get("size") > 10, scope, HANDLE,
                TYPES);

        assertTrue(scoped.test(KEY, row("/home", 20)), "in scope and passes the user filter");
        assertFalse(scoped.test(KEY, row("/etc", 20)), "passes the user filter, another scope's row");
        assertFalse(scoped.test(KEY, row("/home", 5)), "in scope, refused by the user filter");
    }
}
