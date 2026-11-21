/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * The Java half of the pack-view contract (#273, ADR-0045 D5–D7): every case in
 * {@code metadata/vectors/packs/views.json} is validated with a catalog of exactly the packs the case
 * installs, asserting its {@code server} expectation. The client interpreter runs the same cases.
 */
class ViewBindingsVectorTest {

    private static final Path FILE = Path.of("../../metadata/vectors/packs/views.json");

    private static List<JsonNode> cases() throws IOException {
        final List<JsonNode> out = new ArrayList<>();
        new ObjectMapper().readTree(Files.readString(FILE)).path("cases").forEach(out::add);
        return out;
    }

    @TestFactory
    Stream<DynamicTest> viewVectors() throws IOException {
        return cases().stream().map(c -> DynamicTest.dynamicTest(c.path("name").asText(), () -> {
            final List<PackDeclaration> packs = new ArrayList<>();
            for (final JsonNode d : c.path("packs")) {
                packs.add(PackDeclaration.parse(d).declaration());
            }
            final List<MetadataError> errors = new MetadataValidator().validate(c.path("metadata").toString(),
                    new ValidationInputs(Map.of(), new ViewTypeCatalog(packs)));
            final JsonNode server = c.path("server");
            if (server.path("valid").asBoolean()) {
                assertTrue(errors.isEmpty(), () -> "expected valid but got " + errors);
                return;
            }
            assertFalse(errors.isEmpty(), "expected errors");
            if (server.has("errorCount")) {
                assertEquals(server.path("errorCount").asInt(), errors.size(), () -> "errors: " + errors);
            }
            for (final JsonNode want : server.path("errorsContain")) {
                assertTrue(errors.stream().anyMatch(e -> e.message().contains(want.asText())),
                        () -> "expected an error containing \"" + want.asText() + "\" but got " + errors);
            }
        }));
    }

    @Test
    void theFixtureIsActuallyPopulated() throws IOException {
        assertTrue(cases().size() > 20, "got " + cases().size());
    }
}
