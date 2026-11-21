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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Java half of the {@code intl} fixture (ADR-0034 §2/§6).
 *
 * <p>Most of this corpus is the allow-list and the enumerated value sets, and the reason is worth
 * stating: {@code Intl} raises at CONSTRUCTION — in the browser, while painting a cell — for a bad
 * option name, a bad value, or a combination where each key is legal and the pair is not. Publish is
 * the last place an author can still be told, so the rules live here rather than being discovered by
 * a viewer looking at a blank column.
 */
class IntlVectorTest {

    private static final Path VECTORS = Path.of("..", "..", "metadata", "vectors", "format", "intl.json");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private record Case(String name, String ref, JsonNode format, JsonNode server, boolean virtual) {
    }

    private static List<Case> load() throws IOException {
        final JsonNode root = MAPPER.readTree(Files.readString(VECTORS));
        final List<Case> out = new ArrayList<>();
        for (final JsonNode node : root.path("cases")) {
            out.add(new Case(node.path("name").asText(), node.path("ref").asText(),
                    node.path("format"), node.path("server"),
                    "virtual".equals(node.path("table").asText(""))));
        }
        return out;
    }

    static Stream<Case> cases() throws IOException {
        return load().stream();
    }

    /** The one-panel document a case describes — the same shape the TypeScript side builds. */
    private static String document(final Case testCase) {
        final ObjectNode root = MAPPER.createObjectNode();
        root.put("metadataVersion", "1.13");
        root.set("app", MAPPER.createObjectNode().put("id", "a").put("version", "1"));
        root.putArray("dataSources").addObject()
                .put("id", "s1").put("plugin", "p").put("adapterGroup", "g");

        final ArrayNode tables = root.putArray("tables");
        if (testCase.virtual()) {
            // A VIRTUAL table's output schema is derived, so neither publish nor the client can see
            // a column type — which is exactly what this case is for.
            final ObjectNode src = tables.addObject();
            src.put("id", "src").put("type", "source").put("source", "s1");
            src.putArray("key").add("k");
            src.putArray("columns").addObject().put("id", "k").put("type", "string");
            final ObjectNode virtual = tables.addObject();
            virtual.put("id", "t").put("type", "virtual");
            virtual.putArray("key").add("k");
            final ObjectNode stage = virtual.putArray("pipeline").addObject();
            stage.put("op", "project").put("input", "src");
            stage.putArray("columns").add("k");
            return finish(root, testCase);
        }
        final ObjectNode table = tables.addObject();
        table.put("id", "t").put("type", "source").put("source", "s1");
        table.putArray("key").add("k");
        final ArrayNode columns = table.putArray("columns");
        columns.addObject().put("id", "k").put("type", "string");
        columns.addObject().put("id", "count").put("type", "int64");
        columns.addObject().put("id", "price").put("type", "decimal");
        columns.addObject().put("id", "rate").put("type", "float64");
        columns.addObject().put("id", "at").put("type", "timestamp");
        columns.addObject().put("id", "name").put("type", "string");
        return finish(root, testCase);
    }

    /** The panel and view, shared by both table shapes. */
    private static String finish(final ObjectNode root, final Case testCase) {
        final ObjectNode panel = root.putArray("panels").addObject();
        panel.put("id", "p").put("title", "P");
        final ObjectNode view = panel.putObject("view");
        view.put("id", "v").put("type", "table").put("table", "t");
        final ObjectNode column = view.putObject("config").putArray("columns").addObject();
        column.put("ref", testCase.ref());
        column.set("format", testCase.format());
        return root.toString();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void publishAgreesWithTheFixture(final Case testCase) {
        final List<MetadataError> errors = new MetadataValidator().validate(document(testCase));
        if (testCase.server().isTextual() && "accept".equals(testCase.server().asText())) {
            assertTrue(errors.isEmpty(), testCase.name() + " should publish but got: " + errors);
            return;
        }
        final String fragment = testCase.server().path("error").asText();
        assertTrue(errors.stream().anyMatch(e -> e.message().contains(fragment)),
                testCase.name() + " should fail with a message containing '" + fragment
                        + "' but got: " + errors);
    }

    /**
     * The corpus covers both directions and both grammars.
     *
     * <p>An all-accept corpus passes against a validator that never refuses; one with no {@code time}
     * case passes against a validator that only knows numbers; and one with no exactness case passes
     * against a validator that has quietly dropped §6's decimal rules.
     */
    @Test
    void theFixtureCoversWhatItClaimsTo() throws IOException {
        final List<Case> all = load();
        assertTrue(all.size() >= 20, "the intl corpus is suspiciously small: " + all.size());
        assertTrue(all.stream().anyMatch(c -> c.server().isTextual()), "no case expects a clean publish");
        assertTrue(all.stream().anyMatch(c -> !c.server().isTextual()), "no case expects a rejection");
        assertTrue(all.stream().anyMatch(c -> "at".equals(c.ref())), "no case covers the date grammar");
        assertTrue(all.stream().anyMatch(c -> "price".equals(c.ref())),
                "no case covers a DECIMAL column, where §6's exactness rules live");
    }
}
