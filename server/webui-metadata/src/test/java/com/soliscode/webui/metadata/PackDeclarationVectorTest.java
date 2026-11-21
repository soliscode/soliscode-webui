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
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the pack-declaration contract (#273, ADR-0045 D3/D6): every case in
 * {@code metadata/vectors/packs/declarations.json} is parsed by {@link PackDeclaration}; the panel-sdk's
 * TS parser runs the same cases. Accept/reject parity only.
 */
class PackDeclarationVectorTest {

    private static final Path FILE = Path.of("../../metadata/vectors/packs/declarations.json");

    private static List<JsonNode> cases() throws IOException {
        final List<JsonNode> out = new ArrayList<>();
        new ObjectMapper().readTree(Files.readString(FILE)).path("cases").forEach(out::add);
        return out;
    }

    @TestFactory
    Stream<DynamicTest> declarationVectors() throws IOException {
        return cases().stream().map(c -> DynamicTest.dynamicTest(c.path("name").asText(), () -> {
            final PackDeclaration.Parsed parsed = PackDeclaration.parse(c.path("declaration"));
            if (c.path("valid").asBoolean()) {
                assertTrue(parsed.errors().isEmpty(), () -> "expected valid: " + parsed.errors());
                assertNotNull(parsed.declaration());
            } else {
                assertTrue(!parsed.errors().isEmpty(), "expected errors");
                assertNull(parsed.declaration(), "an invalid declaration must not be returned");
            }
        }));
    }

    @Test
    void theFixtureIsActuallyPopulated() throws IOException {
        final List<JsonNode> cases = cases();
        assertTrue(cases.size() > 40, "got " + cases.size());
        assertTrue(cases.stream().anyMatch(c -> c.path("valid").asBoolean()));
        assertTrue(cases.stream().anyMatch(c -> !c.path("valid").asBoolean()));
    }

    @Test
    void aValidDeclarationKeysItsViewTypesByQualifiedType() throws IOException {
        final PackDeclaration d = PackDeclaration.parse(cases().get(0).path("declaration")).declaration();
        assertEquals(List.of("probe.bars"), List.copyOf(d.viewTypes().keySet()));
        assertEquals("byX", d.viewTypes().get("probe.bars").data().upsert());
        assertTrue(d.viewTypes().get("probe.bars").slots().get("time").required());
    }
}
