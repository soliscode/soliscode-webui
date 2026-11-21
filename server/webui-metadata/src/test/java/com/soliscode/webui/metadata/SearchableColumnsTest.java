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
 * {@code searchable} needs a text column (#223, metadataVersion 1.19).
 *
 * <p>The rule exists because the flag decides whether the framework's Search control is OFFERED: a
 * table whose only {@code searchable} column is numeric would advertise a search it cannot run, since
 * full search matches with {@code contains}.
 */
class SearchableColumnsTest {

    private static final ValidationInputs NONE = ValidationInputs.SOURCE_ONLY;

    private static final String VALIDATOR_APP = """
            {
              "metadataVersion": "%s",
              "app": { "id": "a", "version": "1.0.0" },
              "dataSources": [ { "id": "s", "plugin": "p", "adapterGroup": "g" } ],
              "tables": [ {
                "id": "t", "type": "source", "source": "s", "key": ["sym"],
                "columns": [ { "id": "sym", "type": "string" },
                             { "id": "qty", "type": "int64" },
                             { "id": "side", "type": "enum" } ]
              } ],
              "panels": [ {
                "id": "panel.x", "title": "X",
                "view": { "id": "grid", "type": "table", "table": "t",
                  "config": { "search": true, "columns": [ %s ] } }
              } ]
            }
            """;

    private static String doc(final String version, final String columns) {
        return VALIDATOR_APP.formatted(version, columns);
    }

    private static String publish(final String version, final String columns) {
        final MetadataValidationException refused = assertThrows(MetadataValidationException.class,
                () -> new MetadataRepository().publish(doc(version, columns), NONE));
        return refused.getMessage();
    }

    @Test
    void aStringColumnIsAccepted() {
        assertDoesNotThrow(() -> new MetadataRepository()
                .publish(doc("1.19", "{ \"ref\": \"sym\", \"searchable\": true }"), NONE));
    }

    /** `enum` is text too — it is half the pair, and asserting only `string` would miss a narrowing. */
    @Test
    void anEnumColumnIsAccepted() {
        assertDoesNotThrow(() -> new MetadataRepository()
                .publish(doc("1.19", "{ \"ref\": \"side\", \"searchable\": true }"), NONE));
    }

    @Test
    void aNumericColumnIsRefusedAndNamesTheColumnAndItsType() {
        final String message = publish("1.19", "{ \"ref\": \"qty\", \"searchable\": true }");
        assertTrue(message.contains("qty"), message);
        assertTrue(message.contains("int64"), "the author cannot act without knowing why: " + message);
        assertTrue(message.contains("string or enum"), "says what WOULD work: " + message);
    }

    /**
     * The flag is only refused where it is WRONG — a column that does not declare it is untouched even
     * when its type is numeric, which is the accept direction this rule could most easily over-reach on.
     */
    @Test
    void aNumericColumnWithoutTheFlagIsFine() {
        assertDoesNotThrow(() -> new MetadataRepository()
                .publish(doc("1.19", "{ \"ref\": \"sym\", \"searchable\": true }, { \"ref\": \"qty\" }"), NONE));
    }

    /**
     * FENCED: the same document publishes at 1.18, because the rule makes a previously-valid document
     * invalid and refusing it unconditionally would break it on upgrade.
     *
     * <p>The behaviour is unchanged below the fence — the client's own guard still declines to offer the
     * control for a non-text column at every version — so what 1.19 adds is the diagnostic, not the
     * outcome. Without this case the fence is a line of code no test distinguishes from its absence.
     */
    @Test
    void theSameDocumentPublishesBelowTheFence() {
        assertDoesNotThrow(() -> new MetadataRepository()
                .publish(doc("1.18", "{ \"ref\": \"qty\", \"searchable\": true }"), NONE));
    }
}
