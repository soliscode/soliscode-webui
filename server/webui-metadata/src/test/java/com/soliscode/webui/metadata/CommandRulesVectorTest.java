/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.metadata;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The publish half of {@code metadata/vectors/command-compile/} (#313, #316), run here as well as by
 * {@code CommandCompileVectorTest} in webui-command, because {@link CommandRules} lives in this module and
 * its coverage is this module's: the publish verdict and messages each case expects, and the
 * {@link CommandRules#refreshResolver} pairs of every case that compiles. The compile verdict itself, and
 * the publish-implies-compiles invariant, stay with webui-command, which owns the catalog.
 */
final class CommandRulesVectorTest {

    private static final Path FILE =
            Path.of("..", "..", "metadata", "vectors", "command-compile", "cases.json");

    // As in CommandCompileVectorTest: floats read as BigDecimal, so 1e400 re-serializes as written rather
    // than as the string "Infinity".
    private final ObjectMapper mapper =
            new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    @TestFactory
    Stream<DynamicTest> publishVerdictAndRefreshPairs() throws Exception {
        final List<DynamicTest> tests = new ArrayList<>();
        for (final JsonNode vector : mapper.readTree(Files.readString(FILE)).get("cases")) {
            tests.add(DynamicTest.dynamicTest(vector.path("name").asText(), () -> run(vector)));
        }
        assertFalse(tests.isEmpty(), "no command-compile vectors found in " + FILE);
        return tests.stream();
    }

    private void run(final JsonNode vector) {
        final String name = vector.path("name").asText();
        final JsonNode metadata = vector.get("metadata");
        final List<MetadataError> errors = new MetadataValidator().validate(metadata.toString());
        assertEquals(vector.path("server").path("valid").asBoolean(), errors.isEmpty(),
                () -> name + ": publish verdict, errors " + errors);
        for (final JsonNode want : vector.path("server").path("errorsContain")) {
            assertTrue(errors.stream().anyMatch(e -> e.message().contains(want.asText())),
                    () -> name + ": expected an error containing \"" + want.asText() + "\" but got " + errors);
        }
        if (!vector.path("compile").path("ok").asBoolean()) {
            return;
        }
        final Function<JsonNode, List<CommandRules.Refresh>> resolver = CommandRules.refreshResolver(metadata);
        vector.path("compile").path("refreshes").properties().forEach(want -> {
            JsonNode command = null;
            for (final JsonNode candidate : metadata.path("commands")) {
                if (want.getKey().equals(candidate.path("id").asText())) {
                    command = candidate;
                }
            }
            assertTrue(command != null, () -> name + ": no command " + want.getKey());
            final List<List<String>> got = resolver.apply(command).stream()
                    .map(r -> List.of(r.sourceId(), r.tableId())).toList();
            final List<List<String>> expected = new ArrayList<>();
            want.getValue().forEach(pair -> expected.add(List.of(pair.get(0).asText(), pair.get(1).asText())));
            assertEquals(expected, got, () -> name + ": refreshes of " + want.getKey());
        });
    }
}
