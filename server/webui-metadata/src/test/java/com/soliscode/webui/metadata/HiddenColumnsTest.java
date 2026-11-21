/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A view cannot declare every column {@code hidden} (#230, metadataVersion 1.20).
 *
 * <p>The grid disables the chooser's checkbox for the last visible column, so a user cannot hide their
 * way into a headerless view. {@code hidden} is the only thing that can create that state — and the
 * chooser is anchored on a header cell, so such a view has no way back.
 */
class HiddenColumnsTest {

    private static final ValidationInputs NONE = ValidationInputs.SOURCE_ONLY;

    private static final String APP = """
            {
              "metadataVersion": "%s",
              "app": { "id": "a", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
              "tables": [ {
                "id": "t", "type": "source", "source": "s", "key": ["sym"],
                "columns": [ { "id": "sym", "type": "string" }, { "id": "qty", "type": "int64" } ]
              } ],
              "panels": [ {
                "id": "panel.x", "title": "X",
                "view": { "id": "grid", "type": "table", "table": "t",
                  "config": { "columns": [ %s ] } }
              } ]
            }
            """;

    /** A virtual table whose view hides its only declared column — derived schema, so left alone. */
    private static final String VIRTUAL = """
            {
              "metadataVersion": "1.20",
              "app": { "id": "a", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
              "tables": [
                { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                  "columns": [ { "id": "sym", "type": "string" } ] },
                { "id": "v", "type": "virtual", "key": ["sym"],
                  "pipeline": [ { "op": "project", "input": "t", "columns": ["sym"] } ] }
              ],
              "panels": [ { "id": "panel.x", "title": "X",
                "view": { "id": "grid", "type": "table", "table": "v",
                  "config": { "columns": [ { "ref": "sym", "hidden": true } ] } } } ]
            }
            """;

    private static String doc(final String version, final String columns) {
        return APP.formatted(version, columns);
    }

    @Test
    void oneHiddenColumnAmongVisibleOnesIsAccepted() {
        assertDoesNotThrow(() -> new MetadataRepository().publish(doc("1.20",
                "{ \"ref\": \"sym\" }, { \"ref\": \"qty\", \"hidden\": true }"), NONE));
    }

    @Test
    void everyColumnHiddenIsRefusedAndSaysWhy() {
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> new MetadataRepository().publish(doc("1.20",
                        "{ \"ref\": \"sym\", \"hidden\": true }, { \"ref\": \"qty\", \"hidden\": true }"), NONE));
        final String message = refused.getMessage();
        assertTrue(message.contains("render no header"), message);
        assertTrue(message.contains("Leave at least one column visible"),
                "says what WOULD work: " + message);
    }

    /** The single-column case is the one most easily reached by hand. */
    @Test
    void theOnlyColumnHiddenIsRefused() {
        assertTrue(assertThrows(MetadataValidationException.class,
                () -> new MetadataRepository().publish(doc("1.20",
                        "{ \"ref\": \"sym\", \"hidden\": true }"), NONE))
                .getMessage().contains("render no header"));
    }

    /**
     * A view that declares NO columns falls back to the live schema, so there is nothing to hide and
     * nothing to refuse. Without this case the empty array and the all-hidden array are one branch.
     */
    @Test
    void aViewDeclaringNoColumnsIsFine() {
        assertDoesNotThrow(() -> new MetadataRepository().publish("""
                {
                  "metadataVersion": "1.20",
                  "app": { "id": "a", "version": "1.0.0" },
                  "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
                  "tables": [ { "id": "t", "type": "source", "source": "s", "key": ["sym"],
                    "columns": [ { "id": "sym", "type": "string" } ] } ],
                  "panels": [ { "id": "panel.x", "title": "X",
                    "view": { "id": "grid", "type": "table", "table": "t", "config": {} } } ]
                }
                """, NONE));
    }

    /**
     * A STALE ref is not a survivor (review finding). The client drops a configured column that is not
     * in the live schema, so a view declaring one real hidden column beside a ref the table no longer
     * has resolves to zero visible columns — and the raw-array count saw the stale ref as the survivor
     * and let it publish. This is the realistic shape of the bug: a table drops a column, the view
     * still lists it, and some other column is declared off.
     */
    @Test
    void aRefTheTableNoLongerHasDoesNotCountAsTheSurvivor() {
        assertTrue(assertThrows(MetadataValidationException.class,
                () -> new MetadataRepository().publish(doc("1.20",
                        "{ \"ref\": \"sym\", \"hidden\": true }, { \"ref\": \"wasDropped\" }"), NONE))
                .getMessage().contains("render no header"));
    }

    /**
     * …but where NONE of the refs resolves, the client falls back to the whole schema — the same path
     * as declaring no columns at all — so every column shows and there is nothing to refuse. This is
     * the case the obvious fix for the one above gets wrong: intersecting with the schema and then
     * asking "are all of them hidden" answers YES for an empty intersection, and refuses a view that
     * renders perfectly well.
     */
    @Test
    void aColumnListThatHasGoneENTIRELYStaleIsNotRefused() {
        assertDoesNotThrow(() -> new MetadataRepository().publish(doc("1.20",
                "{ \"ref\": \"goneA\", \"hidden\": true }, { \"ref\": \"goneB\", \"hidden\": true }"), NONE));
    }

    /**
     * A VIRTUAL table is left alone, the same split {@code searchable} makes: its output schema is
     * derived by pipeline reconcile, so what resolves is not knowable here, and failing closed would
     * refuse a view that works.
     */
    @Test
    void aVirtualTableIsLeftAlone() {
        assertDoesNotThrow(() -> new MetadataRepository().publish(VIRTUAL, NONE));
    }

    /**
     * FENCED: the same document publishes at 1.19, because the rule makes a previously-valid document
     * invalid. Below the fence the client does not read `hidden` at all, so such a document renders
     * every column — refusing it unconditionally would break it on upgrade. Without this case the
     * fence is a line no test distinguishes from its absence.
     */
    @Test
    void theSameDocumentPublishesBelowTheFence() {
        assertDoesNotThrow(() -> new MetadataRepository().publish(doc("1.19",
                "{ \"ref\": \"sym\", \"hidden\": true }, { \"ref\": \"qty\", \"hidden\": true }"), NONE));
    }
}
