/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Publish refuses a {@code settings[]} default its own declaration does not accept (#271, ADR-0045 D7).
 * The value rule itself is pinned by the shared vectors ({@link SettingValuesVectorTest}); these pin the
 * WIRING: which declarations are checked, at which versions, and where the error points.
 */
class SettingDefaultTest {

    private final MetadataValidator validator = new MetadataValidator();

    private static String doc(final String version, final String settings) {
        return "{ \"metadataVersion\": \"" + version + "\", \"app\": { \"id\": \"a\", \"version\": \"1\" },"
                + " \"settings\": [ " + settings + " ] }";
    }

    private List<MetadataError> errors(final String json) {
        return validator.validate(json);
    }

    @Test
    void anOutOfBoundsDefaultIsRefusedAtTheDefault() {
        final List<MetadataError> e = errors(doc("1.21", """
                { "id": "grid.flashDurationMs", "title": "Flash", "type": "integer", "default": 4000,
                  "minimum": 0, "maximum": 2000, "scopes": ["global"] }"""));
        assertEquals(1, e.size(), () -> String.valueOf(e));
        assertEquals("/settings/0/default", e.get(0).path());
        assertTrue(e.get(0).message().contains("not a valid 'integer' value"), e.get(0).message());
    }

    @Test
    void theCheckIsNotVersionGated() {
        // The client reads settings[] at every version and drops a failing default at every version.
        assertEquals(1, errors(doc("1.0", """
                { "id": "x", "title": "X", "type": "enum", "values": ["a", "b"], "default": "c",
                  "scopes": ["global"] }""")).size());
    }

    @Test
    void everyDeclarationIsChecked() {
        final List<MetadataError> e = errors(doc("1.21", """
                { "id": "ok", "title": "Ok", "type": "boolean", "default": true, "scopes": ["global"] },
                { "id": "bad", "title": "Bad", "type": "boolean", "default": "yes", "scopes": ["global"] }"""));
        assertEquals(1, e.size(), () -> String.valueOf(e));
        assertEquals("/settings/1/default", e.get(0).path());
    }

    @Test
    void validDefaultsOfEveryCoveredTypePublishCleanly() {
        assertTrue(errors(doc("1.21", """
                { "id": "b", "title": "B", "type": "boolean", "default": false, "scopes": ["global"] },
                { "id": "s", "title": "S", "type": "string", "default": "x", "scopes": ["global"] },
                { "id": "c", "title": "C", "type": "color", "default": "#fff", "scopes": ["global"] },
                { "id": "e", "title": "E", "type": "enum", "values": [1, 2], "default": 2, "scopes": ["global"] },
                { "id": "i", "title": "I", "type": "integer", "default": 5, "minimum": 0, "scopes": ["global"] },
                { "id": "n", "title": "N", "type": "number", "default": 0.5, "scopes": ["global"] },
                { "id": "d", "title": "D", "type": "duration", "default": 100, "scopes": ["global"] },
                { "id": "m", "title": "M", "type": "decimal", "default": "0x10", "scopes": ["global"] }
                """)).isEmpty());
    }

    @Test
    void anAbsentOrNullDefaultMeansNoDefault() {
        assertTrue(errors(doc("1.21", """
                { "id": "a", "title": "A", "type": "integer", "minimum": 1, "scopes": ["global"] },
                { "id": "n", "title": "N", "type": "integer", "default": null, "minimum": 1, "scopes": ["global"] }
                """)).isEmpty());
    }

    @Test
    void typesOutsideTheRuleAreLeftToTheirOwnChecks() {
        // soundRef is AssetRef's (a relative path passes it); an unknown type is dropped whole by the
        // client, so its default is never seen and is not this rule's business.
        assertTrue(errors(doc("1.21", """
                { "id": "p", "title": "P", "type": "soundRef", "default": "sounds/p.mp3", "scopes": ["global"] },
                { "id": "u", "title": "U", "type": "mystery", "default": 1, "scopes": ["global"] }
                """)).isEmpty());
    }
}
