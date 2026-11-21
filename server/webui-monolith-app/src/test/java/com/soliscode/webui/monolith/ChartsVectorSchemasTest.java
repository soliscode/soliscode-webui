/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.monolith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.ViewTypeCatalog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The charts vectors' hand-written {@code virtualSchemas} (#272) are what the real compiler produces.
 *
 * <p>{@code webui-metadata}, where the vectors run against the validator, cannot compile a virtual table,
 * so each case states its schemas. A field that disagreed with the compiler would test the validator
 * against a table that does not exist. This compiles every such case's virtual tables, in the module
 * that can, and requires the two to match exactly, names and types.
 */
class ChartsVectorSchemasTest {

    private static final Path VECTORS = Path.of("../../metadata/vectors/charts/charts.json");

    @Test
    void everyStatedVirtualSchemaIsTheCompiledOne() throws IOException {
        final ObjectMapper mapper = new ObjectMapper();
        int checked = 0;
        for (final JsonNode vector : mapper.readTree(Files.readString(VECTORS)).path("cases")) {
            final JsonNode stated = vector.path("virtualSchemas");
            if (!stated.isObject()) {
                continue;
            }
            final String name = vector.path("name").asText();
            final Map<String, Map<String, String>> compiled =
                    MetadataService.validateVirtualTables(vector.path("metadata").toString(), ViewTypeCatalog.CORE)
                            .virtualSchemas();
            final Map<String, Map<String, String>> expected = new LinkedHashMap<>();
            stated.properties().forEach(table -> {
                final Map<String, String> columns = new LinkedHashMap<>();
                table.getValue().properties().forEach(c -> columns.put(c.getKey(), c.getValue().asText()));
                expected.put(table.getKey(), columns);
            });
            assertEquals(expected, compiled, () -> name + ": stated virtualSchemas differ from the compiler's");
            checked++;
        }
        assertTrue(checked >= 4, "expected the #272 virtual-table cases, checked " + checked);
    }
}
