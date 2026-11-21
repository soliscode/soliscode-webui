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
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the app-theme token-graph cross-language contract (#88): every case in
 * {@code metadata/vectors/themes/validation-cases-v1.json} is wrapped in a metadata document and fed to
 * {@link MetadataValidator}, asserting the shared {@code server} expectation ({@code valid} /
 * {@code errorsContain}) over the {@code /themes} errors. The TS resolver runs the SAME cases against the
 * {@code client} expectation (throws on a cycle, tolerates an unresolved reference) — neither side may
 * drift from the corpus.
 */
final class ThemesVectorTest {

    private static final Path FIXTURE =
            Path.of("..", "..", "metadata", "vectors", "themes", "validation-cases-v1.json");

    private final ObjectMapper mapper = new ObjectMapper();
    private final MetadataValidator validator = new MetadataValidator();

    @TestFactory
    Stream<DynamicTest> themeVectors() throws Exception {
        final JsonNode doc = mapper.readTree(Files.readString(FIXTURE));
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode vector : doc.get("cases")) {
            tests.add(testFor(vector));
        }
        assertFalse(tests.isEmpty(), "no theme vectors found in " + FIXTURE);
        return tests.stream();
    }

    private DynamicTest testFor(final JsonNode vector) {
        final String name = vector.path("name").asText();
        return DynamicTest.dynamicTest(name, () -> {
            // Filter to /themes errors so the (deliberately minimal) surrounding document can't affect the
            // assertion — only the theme's own outcome is under test.
            final List<MetadataError> themeErrors = validator.validate(wrap(vector.get("theme"))).stream()
                    .filter(e -> e.path().startsWith("/themes"))
                    .toList();
            final JsonNode server = vector.path("server");
            if (server.path("valid").asBoolean()) {
                assertTrue(themeErrors.isEmpty(), () -> name + ": expected valid but got " + themeErrors);
                return;
            }
            assertFalse(themeErrors.isEmpty(), () -> name + ": expected theme validation errors");
            for (final JsonNode want : server.path("errorsContain")) {
                final String needle = want.asText();
                assertTrue(themeErrors.stream().anyMatch(e -> e.message().contains(needle)),
                        () -> name + ": expected a theme error containing \"" + needle + "\" but got " + themeErrors);
            }
        });
    }

    /** Wrap one {@code themes[]} entry in an otherwise-valid metadata document. */
    private String wrap(final JsonNode theme) {
        final ObjectNode doc = mapper.createObjectNode();
        doc.put("metadataVersion", "1.0");
        final ObjectNode app = doc.putObject("app");
        app.put("id", "test");
        app.put("name", "Test");
        app.put("version", "1.0.0");
        doc.putArray("themes").add(theme.deepCopy());
        return doc.toString();
    }
}
