/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The deployment's view types (#273, ADR-0045 D6). */
class ViewTypeCatalogTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode probe() throws IOException {
        return MAPPER.readTree(Files.readString(Path.of("../../metadata/vectors/packs/declarations.json")))
                .path("cases").get(0).path("declaration");
    }

    /** Pinned to the client's CONSUMED_BY_VIEW_TYPE by the shared fixture, so the two cannot drift. */
    @Test
    void theCoreConsumedSettingsAreTheSharedFixture() throws IOException {
        final JsonNode fixture = MAPPER.readTree(Files.readString(
                Path.of("../../metadata/vectors/view-types/consumed-settings.json"))).path("consumedSettings");
        final Map<String, List<String>> expected = new LinkedHashMap<>();
        fixture.properties().forEach(e -> {
            final List<String> ids = new ArrayList<>();
            e.getValue().forEach(id -> ids.add(id.asText()));
            expected.put(e.getKey(), ids);
        });
        assertEquals(expected, ViewTypeCatalog.CORE_CONSUMED_SETTINGS);
    }

    @Test
    void twoDeclarationsWithOneIdAreRefusedNamingIt() throws IOException {
        final PackDeclaration d = PackDeclaration.parse(probe()).declaration();
        final IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> new ViewTypeCatalog(List.of(d, d)));
        assertTrue(e.getMessage().contains("'probe'"), e.getMessage());
    }

    @Test
    void anInvalidDeclarationFailsTheLoadNamingWhereItCameFrom() throws IOException {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ViewTypeCatalog.fromDeclarations(Map.of("jar:/packs/x/pack.json", MAPPER.readTree("{}"))));
        assertTrue(e.getMessage().contains("jar:/packs/x/pack.json"), e.getMessage());
    }

    @Test
    void aLoadedPackExposesItsQualifiedTypesAndNamespace() throws IOException {
        final ViewTypeCatalog c = ViewTypeCatalog.fromDeclarations(Map.of("probe", probe()));
        assertNotNull(c.declaredType("probe.bars"));
        assertEquals(List.of("probe"), List.copyOf(c.packIds()));
        assertEquals(List.of("grid.flashDurationMs"), c.coreConsumedSettings("table"));
    }
}
