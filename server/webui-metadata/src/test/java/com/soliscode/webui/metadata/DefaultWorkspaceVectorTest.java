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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of ADR-0049 (#282): every case in {@code metadata/vectors/default-workspace/cases.json} is
 * validated whole, asserting its {@code server} expectation. The client interpreter runs the same cases
 * for what it keeps.
 */
class DefaultWorkspaceVectorTest {

    private static final Path FILE = Path.of("../../metadata/vectors/default-workspace/cases.json");

    private static List<JsonNode> cases() throws IOException {
        final List<JsonNode> out = new ArrayList<>();
        new ObjectMapper().readTree(Files.readString(FILE)).path("cases").forEach(out::add);
        return out;
    }

    @TestFactory
    Stream<DynamicTest> everyCase() throws IOException {
        return cases().stream().map(c -> DynamicTest.dynamicTest(c.path("name").asText(), () -> {
            final List<MetadataError> errors = new MetadataValidator().validate(c.path("metadata").toString());
            final JsonNode server = c.path("server");
            if (server.path("valid").asBoolean()) {
                assertTrue(errors.isEmpty(), () -> "expected valid but got " + errors);
                return;
            }
            assertFalse(errors.isEmpty(), "expected errors");
            for (final JsonNode want : server.path("errorsContain")) {
                assertTrue(errors.stream().anyMatch(e -> e.message().contains(want.asText())),
                        () -> "expected an error containing \"" + want.asText() + "\" but got " + errors);
            }
        }));
    }

    @Test
    void theFixtureIsActuallyPopulated() throws IOException {
        assertTrue(cases().size() >= 25, "got " + cases().size());
    }
}
