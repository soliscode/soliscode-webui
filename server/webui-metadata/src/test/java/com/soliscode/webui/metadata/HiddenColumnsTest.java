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

    private static String doc(final String version, final String columns) {
        return APP.formatted(version, columns);
    }

    @Test
    void oneHiddenColumnAmongVisibleOnesIsAccepted() {
        assertDoesNotThrow(() -> new MetadataRepository().publish(doc("1.20",
                "{ \"ref\": \"sym\" }, { \"ref\": \"qty\", \"hidden\": true }")));
    }

    @Test
    void everyColumnHiddenIsRefusedAndSaysWhy() {
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> new MetadataRepository().publish(doc("1.20",
                        "{ \"ref\": \"sym\", \"hidden\": true }, { \"ref\": \"qty\", \"hidden\": true }")));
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
                        "{ \"ref\": \"sym\", \"hidden\": true }")))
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
                """));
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
                "{ \"ref\": \"sym\", \"hidden\": true }, { \"ref\": \"qty\", \"hidden\": true }")));
    }
}
