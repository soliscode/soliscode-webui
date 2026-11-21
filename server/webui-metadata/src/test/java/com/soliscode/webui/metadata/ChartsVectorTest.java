/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the chart-type / gauge-binding cross-language contract (#122/#123): every case in
 * {@code metadata/vectors/charts/} is fed to {@link MetadataValidator}, asserting the shared
 * {@code server} expectation ({@code valid} / {@code errorsContain}). The TS app-shell interpreter runs
 * the SAME cases against its {@code client} expectation (the parsed chartConfig / the unsupported-type
 * placeholder) — neither side may drift from the corpus.
 */
final class ChartsVectorTest {

    private static final Path VECTOR_DIR = Path.of("..", "..", "metadata", "vectors", "charts");

    private final ObjectMapper mapper = new ObjectMapper();
    private final MetadataValidator validator = new MetadataValidator();

    @TestFactory
    Stream<DynamicTest> chartsVectors() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        try (Stream<Path> files = Files.list(VECTOR_DIR)) {
            for (final Path file : files.filter(f -> f.toString().endsWith(".json")).toList()) {
                final JsonNode doc = mapper.readTree(Files.readString(file));
                for (final JsonNode vector : doc.get("cases")) {
                    tests.add(testFor(vector));
                }
            }
        }
        assertFalse(tests.isEmpty(), "no chart vectors found under " + VECTOR_DIR);
        return tests.stream();
    }

    /**
     * A case's {@code virtualSchemas} as the compiled virtual-table schemas a production publish passes
     * (#272); without the field, {@link ValidationInputs#SOURCE_ONLY}.
     */
    static ValidationInputs inputsOf(final JsonNode vector) {
        final JsonNode declared = vector.path("virtualSchemas");
        if (!declared.isObject()) {
            return ValidationInputs.SOURCE_ONLY;
        }
        final Map<String, Map<String, String>> schemas = new LinkedHashMap<>();
        declared.properties().forEach(table -> {
            final Map<String, String> columns = new LinkedHashMap<>();
            table.getValue().properties().forEach(c -> columns.put(c.getKey(), c.getValue().asText()));
            schemas.put(table.getKey(), columns);
        });
        return new ValidationInputs(schemas, ViewTypeCatalog.CORE);
    }

    private DynamicTest testFor(final JsonNode vector) {
        final String name = vector.path("name").asText();
        return DynamicTest.dynamicTest(name, () -> {
            final List<MetadataError> errors =
                    validator.validate(vector.get("metadata").toString(), inputsOf(vector));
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
