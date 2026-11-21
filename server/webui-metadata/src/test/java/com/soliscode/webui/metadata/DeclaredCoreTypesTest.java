/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
 * The declared core view types (ADR-0052, #278): the runtime resource is the shared fixture, its names are
 * {@link DeclaredCoreTypes#NAMES}, and {@link PackDeclaration#parseCoreViewType} runs the same accept/reject
 * cases as panel-sdk's {@code parseCoreViewType}.
 */
class DeclaredCoreTypesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path VECTORS = Path.of("../../metadata/vectors/view-types");

    private static JsonNode fixture(final String file) throws IOException {
        return JSON.readTree(Files.readString(VECTORS.resolve(file)));
    }

    @Test
    void theRuntimeResourceIsTheSharedFixture() throws IOException {
        try (InputStream in = DeclaredCoreTypes.class.getResourceAsStream("core-view-types.json")) {
            assertNotNull(in);
            assertEquals(fixture("core-view-types.json"), JSON.readTree(in));
        }
    }

    @Test
    void theLiteralNamesAreTheFixturesNames() throws IOException {
        final Set<String> names = new LinkedHashSet<>();
        fixture("core-view-types.json").path("viewTypes")
                .forEach(e -> names.add(e.path("declaration").path("name").asText()));
        assertEquals(names, DeclaredCoreTypes.NAMES);
        assertEquals(names, DeclaredCoreTypes.all().keySet());
    }

    @Test
    void theCatalogAnswersForADeclaredCoreTypeInEveryCatalog() {
        final PackDeclaration.ViewType kpi = ViewTypeCatalog.CORE.declaredType("kpi");
        assertNotNull(kpi);
        assertEquals("kpi", kpi.name());
        assertTrue(kpi.slots().get("value").required());
        assertEquals("1.32", ViewTypeCatalog.CORE.coreType("kpi").since());
        assertNotNull(new ViewTypeCatalog(List.of()).declaredType("kpi"));
        assertNull(ViewTypeCatalog.CORE.declaredType("table"), "an undeclared core type has no declaration");
        assertNull(ViewTypeCatalog.CORE.coreType("probe.bars"));
    }

    @Test
    void aDeclaredCoreNameIsAReservedPackId() {
        for (final String name : DeclaredCoreTypes.NAMES) {
            assertTrue(PackDeclaration.RESERVED_IDS.contains(name), name);
        }
    }

    @TestFactory
    Stream<DynamicTest> parseVectors() throws IOException {
        final List<JsonNode> cases = new ArrayList<>();
        fixture("core-view-type-cases.json").path("cases").forEach(cases::add);
        assertTrue(cases.size() > 10, "got " + cases.size());
        return cases.stream().map(c -> DynamicTest.dynamicTest(c.path("name").asText(), () -> {
            final PackDeclaration.CoreParsed parsed = PackDeclaration.parseCoreViewType(c.path("entry"));
            if (c.path("valid").asBoolean()) {
                assertTrue(parsed.errors().isEmpty(), () -> "expected valid: " + parsed.errors());
                assertNotNull(parsed.coreType());
            } else {
                assertTrue(!parsed.errors().isEmpty(), "expected errors");
                assertNull(parsed.coreType(), "an invalid type must not be returned");
            }
        }));
    }
}
