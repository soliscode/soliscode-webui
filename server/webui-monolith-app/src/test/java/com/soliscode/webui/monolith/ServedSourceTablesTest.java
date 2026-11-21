/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.protocol.generated.v1.ColumnType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The metadata → served-set derivation (demo-system-app.md §serving path): in-group source tables
 * with declaration-order schemas, the keyless skip (reconciler parity), the out-of-group tree gate,
 * empty-is-legal, and the two fail-fast branches. The fail-fast cases are unreachable through
 * publish-validated metadata (the validator rejects unknown sources and unknown column types) —
 * they guard hand-fed or future-versioned definitions, so they are pinned directly here.
 */
class ServedSourceTablesTest {

    private static final String GROUP = "monolith";

    private static AppDefinition definition(final String json) {
        return new AppDefinition("test-app", "1.0.0", "etag", json);
    }

    @Test
    void derivesInGroupSourceTablesWithDeclarationOrderSchemas() {
        final ServedSourceTables served = ServedSourceTables.derive(definition("""
                {"dataSources": [{"id": "s1", "plugin": "p", "adapterGroup": "monolith"},
                                 {"id": "other", "plugin": "p", "adapterGroup": "elsewhere"}],
                 "tables": [
                   {"id": "b", "type": "source", "source": "s1", "key": ["k"],
                    "columns": [{"id": "k", "type": "string"}, {"id": "v", "type": "float64"}]},
                   {"id": "a", "type": "source", "source": "s1", "key": ["k"],
                    "columns": [{"id": "k", "type": "int64"}, {"id": "t", "type": "timestamp"}]},
                   {"id": "theirs", "type": "source", "source": "other", "key": ["k"],
                    "columns": [{"id": "k", "type": "string"}]},
                   {"id": "virt", "type": "virtual", "source": "s1"}
                 ]}"""), GROUP);

        assertEquals(List.of("b", "a"), List.copyOf(served.tables().keySet()),
                "declaration order, in-group only, source tables only");
        assertEquals(ColumnType.COLUMN_TYPE_FLOAT64, served.tables().get("b").get(1).getType());
        assertEquals(ColumnType.COLUMN_TYPE_TIMESTAMP, served.tables().get("a").get(1).getType());
        // Exactly the declared ids, nothing added: publish checks a hierarchy parentKey against the
        // declared columns (HierarchyViews, #325), so SUBSCRIBE must see the same set.
        assertEquals(List.of("k", "v"), served.tables().get("b").stream().map(c -> c.getId()).toList());
        assertNull(served.treeSchema(), "no tree declared");
    }

    @Test
    void keylessInGroupTableIsSkippedNotFatalMatchingTheReconciler() {
        final ServedSourceTables served = ServedSourceTables.derive(definition("""
                {"dataSources": [{"id": "s1", "plugin": "p", "adapterGroup": "monolith"}],
                 "tables": [{"id": "keyless", "type": "source", "source": "s1", "key": [],
                             "columns": [{"id": "k", "type": "string"}]}]}"""), GROUP);
        assertTrue(served.tables().isEmpty());
    }

    @Test
    void treeGateFollowsAnOutOfGroupDeclarationAndDerivesItsSchema() {
        final ServedSourceTables served = ServedSourceTables.derive(definition("""
                {"dataSources": [{"id": "src.sim", "plugin": "p"}],
                 "tables": [{"id": "tree", "type": "source", "source": "src.sim", "key": ["id"],
                             "columns": [{"id": "id", "type": "string"},
                                         {"id": "parent", "type": "string"},
                                         {"id": "label", "type": "string"}]}]}"""), GROUP);
        assertTrue(served.tables().isEmpty(), "the group-less placeholder source is not served here");
        assertEquals(3, served.treeSchema().size());
        assertEquals("parent", served.treeSchema().get(1).getId());
    }

    @Test
    void anEmptyInGroupSetIsLegalNotFatal() {
        final ServedSourceTables served = ServedSourceTables.derive(
                definition("{\"dataSources\": [], \"tables\": []}"), GROUP);
        assertTrue(served.tables().isEmpty());
        assertNull(served.treeSchema());
    }

    @Test
    void aTableBoundToAnUndeclaredDataSourceFailsFast() {
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ServedSourceTables.derive(definition("""
                        {"dataSources": [],
                         "tables": [{"id": "orphan", "type": "source", "source": "ghost", "key": ["k"],
                                     "columns": [{"id": "k", "type": "string"}]}]}"""), GROUP));
        assertTrue(e.getMessage().contains("orphan") && e.getMessage().contains("ghost"),
                "the failure names the table and the missing source");
    }

    @Test
    void anUnmappableColumnTypeFailsFast() {
        final IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ServedSourceTables.derive(definition("""
                        {"dataSources": [{"id": "s1", "plugin": "p", "adapterGroup": "monolith"}],
                         "tables": [{"id": "t", "type": "source", "source": "s1", "key": ["k"],
                                     "columns": [{"id": "k", "type": "uuid"}]}]}"""), GROUP));
        assertTrue(e.getMessage().contains("uuid"), "the failure names the unmappable type");
    }

    @Test
    void unparseableJsonFailsFast() {
        assertThrows(IllegalStateException.class,
                () -> ServedSourceTables.derive(definition("{not json"), GROUP));
    }
}
