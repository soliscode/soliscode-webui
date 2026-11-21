/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The shared theme token name/value vectors (#310): {@code metadata/vectors/themes/token-values-v1.json},
 * also run by {@code token-values.test.ts}. The server's {@link ThemeTokenValues} must agree with the
 * client's {@code token-values.ts} on every case.
 */
class TokenValuesVectorTest {

    private static final Path FIXTURE =
            Path.of("..", "..", "metadata", "vectors", "themes", "token-values-v1.json");

    private static JsonNode vectors() throws Exception {
        return new ObjectMapper().readTree(Files.readString(FIXTURE));
    }

    @TestFactory
    Stream<DynamicTest> namesAndValues() throws Exception {
        final JsonNode v = vectors();
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode n : v.path("names").path("valid")) {
            tests.add(DynamicTest.dynamicTest("name ok: " + n.asText(),
                    () -> assertTrue(ThemeTokenValues.isTokenName(n.asText()))));
        }
        for (final JsonNode n : v.path("names").path("invalid")) {
            tests.add(DynamicTest.dynamicTest("name refused: " + n.toString(),
                    () -> assertFalse(ThemeTokenValues.isTokenName(n.asText()))));
        }
        for (final ThemeTokenValues.Kind kind : ThemeTokenValues.Kind.values()) {
            final JsonNode group = v.path(kind == ThemeTokenValues.Kind.COLOR ? "color" : "density");
            for (final JsonNode value : group.path("valid")) {
                tests.add(DynamicTest.dynamicTest(kind + " ok: " + value.toString(),
                        () -> assertTrue(ThemeTokenValues.isTokenValue(kind, value.asText()))));
            }
            for (final JsonNode value : group.path("invalid")) {
                tests.add(DynamicTest.dynamicTest(kind + " refused: " + value.toString(),
                        () -> assertFalse(ThemeTokenValues.isTokenValue(kind, value.asText()))));
            }
        }
        return tests.stream();
    }

    @Test
    void everyForbiddenCharacterInsertedIntoAValidValueIsRefused() throws Exception {
        final JsonNode v = vectors();
        for (final ThemeTokenValues.Kind kind : ThemeTokenValues.Kind.values()) {
            final JsonNode group = v.path(kind == ThemeTokenValues.Kind.COLOR ? "color" : "density");
            for (final JsonNode valid : group.path("valid")) {
                final String value = valid.asText();
                if (value.isEmpty()) {
                    continue;
                }
                final int middle = value.length() / 2;
                for (final JsonNode ch : v.path("forbidden").path("chars")) {
                    final String c = ch.asText();
                    for (final String bad : List.of(c + value,
                            value.substring(0, middle) + c + value.substring(middle), value + c)) {
                        assertFalse(ThemeTokenValues.isTokenValue(kind, bad), bad);
                    }
                }
            }
        }
    }

    @Test
    void theBundledTokenBasePassesTheRule() throws Exception {
        // The server's base case: every built-in name and value the publish check merges an app theme onto.
        final JsonNode base = new ObjectMapper().readTree(MetadataValidator.class.getResourceAsStream(
                "/theme/token-base-v1.json"));
        int checked = 0;
        for (final String mode : List.of("light", "dark")) {
            for (final var field : base.path(mode).properties()) {
                final String value = field.getValue().asText();
                assertTrue(ThemeTokenValues.isTokenName(field.getKey()), field.getKey());
                assertTrue(ThemeTokenValues.isTokenValue(ThemeTokenValues.Kind.COLOR, value)
                        || ThemeTokenValues.isTokenValue(ThemeTokenValues.Kind.DENSITY, value),
                        () -> field.getKey() + "=" + value);
                checked++;
            }
        }
        assertTrue(checked > 100, "the base was read: " + checked);
    }

    @Test
    void lengthCap() throws Exception {
        assertEquals(200, ThemeTokenValues.MAX_VALUE_LENGTH);
        for (final JsonNode c : vectors().path("lengthCap").path("cases")) {
            final ThemeTokenValues.Kind kind = "density".equals(c.path("kind").asText())
                    ? ThemeTokenValues.Kind.DENSITY : ThemeTokenValues.Kind.COLOR;
            final String value = c.path("unit").asText().repeat(c.path("count").asInt()) + c.path("suffix").asText();
            assertEquals(c.path("valid").asBoolean(), ThemeTokenValues.isTokenValue(kind, value),
                    () -> c.path("unit").asText() + "x" + c.path("count").asInt());
        }
    }

    @Test
    void noAcceptedValueCarriesABreakoutCharacter() throws Exception {
        final JsonNode v = vectors();
        for (final String group : List.of("color", "density")) {
            for (final JsonNode value : v.path(group).path("valid")) {
                assertFalse(value.asText().matches("(?s).*([;{}\"'<>\\\\*@:]|url\\().*"), value.asText());
            }
        }
    }
}
