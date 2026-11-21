/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.command;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.soliscode.webui.metadata.AppDefinition;
import com.soliscode.webui.metadata.MetadataError;
import com.soliscode.webui.metadata.MetadataValidator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The two gates a command crosses, on one fixture (#313): publish ({@link MetadataValidator}) and the
 * catalog compile that activation and boot run ({@link CommandCatalog#compile}). A document that publishes
 * but does not compile publishes cleanly and then either stops the monolith at boot or silently keeps the
 * previous catalog on hot-swap. So every case asserts each gate's verdict, and the invariant between them:
 * publish-valid implies compiles.
 */
final class CommandCompileVectorTest {

    private static final Path FILE =
            Path.of("..", "..", "metadata", "vectors", "command-compile", "cases.json");

    // Floats read as BigDecimal so a case's document re-serializes as written: the default mapper turns
    // 1e400 into the double Infinity and writes it back as the STRING "Infinity", which would pin the
    // non-number rule instead of the finite-number one.
    private final ObjectMapper mapper =
            new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    @TestFactory
    Stream<DynamicTest> publishAndCompileAgree() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode vector : mapper.readTree(Files.readString(FILE)).get("cases")) {
            tests.add(DynamicTest.dynamicTest(vector.path("name").asText(), () -> run(vector)));
        }
        assertFalse(tests.isEmpty(), "no command-compile vectors found in " + FILE);
        return tests.stream();
    }

    private void run(final JsonNode vector) {
        final String name = vector.path("name").asText();
        final String json = vector.get("metadata").toString();
        final List<MetadataError> errors = new MetadataValidator().validate(json);
        final AppDefinition app = new AppDefinition("a", "1", "etag", json);

        final boolean publishes = errors.isEmpty();
        assertEquals(vector.path("server").path("valid").asBoolean(), publishes,
                () -> name + ": publish verdict, errors " + errors);
        for (final JsonNode want : vector.path("server").path("errorsContain")) {
            assertTrue(errors.stream().anyMatch(e -> e.message().contains(want.asText())),
                    () -> name + ": expected an error containing \"" + want.asText() + "\" but got " + errors);
        }
        if (vector.path("compile").path("ok").asBoolean()) {
            final CommandCatalog catalog = assertDoesNotThrow(() -> CommandCatalog.compile(app), name);
            // `refreshes` (#316): each named command's compiled (source, table) pairs, in order.
            vector.path("compile").path("refreshes").properties().forEach(want -> {
                final List<List<String>> got = catalog.find(want.getKey()).orElseThrow().refreshes().stream()
                        .map(r -> List.of(r.sourceId(), r.tableId())).toList();
                final List<List<String>> expected = new ArrayList<>();
                want.getValue().forEach(pair -> expected.add(List.of(pair.get(0).asText(), pair.get(1).asText())));
                assertEquals(expected, got, () -> name + ": refreshes of " + want.getKey());
            });
        } else {
            final IllegalArgumentException thrown =
                    assertThrows(IllegalArgumentException.class, () -> CommandCatalog.compile(app), name);
            final String want = vector.path("compile").path("errorContains").asText("");
            assertTrue(thrown.getMessage().contains(want), () -> name + ": compile threw " + thrown.getMessage());
        }
        if (publishes) {
            // The invariant, independent of the case's own expectations.
            assertDoesNotThrow(() -> CommandCatalog.compile(app), name + ": publishes but does not compile");
        }
    }
}
