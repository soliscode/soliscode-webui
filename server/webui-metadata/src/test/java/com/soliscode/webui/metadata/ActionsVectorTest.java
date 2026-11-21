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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the ADR-0019 Phase A actions[] + chrome cross-language contract: every case in
 * {@code metadata/vectors/actions-framework/} is fed to {@link MetadataValidator}, asserting the shared
 * {@code server} expectation ({@code valid} / {@code errorsContain}). The TS app-shell interpreter runs
 * the SAME cases against its {@code client} expectation — neither side may drift from the corpus.
 */
final class ActionsVectorTest {

    private static final Path VECTOR_DIR =
            Path.of("..", "..", "metadata", "vectors", "actions-framework");

    private final ObjectMapper mapper = new ObjectMapper();
    private final MetadataValidator validator = new MetadataValidator();

    @TestFactory
    Stream<DynamicTest> actionsVectors() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        try (Stream<Path> files = Files.list(VECTOR_DIR)) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                final JsonNode doc = mapper.readTree(Files.readString(file));
                for (final JsonNode vector : doc.get("cases")) {
                    tests.add(testFor(vector));
                }
            }
        }
        assertFalse(tests.isEmpty(), "no action vectors found under " + VECTOR_DIR);
        return tests.stream();
    }

    private DynamicTest testFor(final JsonNode vector) {
        final String name = vector.path("name").asText();
        return DynamicTest.dynamicTest(name, () -> {
            final List<MetadataError> errors = validator.validate(vector.get("metadata").toString());
            final JsonNode server = vector.path("server");
            if (server.path("valid").asBoolean()) {
                assertTrue(errors.isEmpty(), () -> name + ": expected valid but got " + errors);
                return;
            }
            assertFalse(errors.isEmpty(), () -> name + ": expected validation errors");
            for (final JsonNode want : server.path("errorsContain")) {
                final String needle = want.asText();
                assertTrue(errors.stream().anyMatch(e -> e.message().contains(needle)),
                        () -> name + ": expected an error containing \"" + needle + "\" but got " + errors);
            }
        });
    }
}
